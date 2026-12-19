package com.kerenpandi.displayvirtual

import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent

/**
 * Low-latency input path to the Shizuku UserService.
 * Every event is a one-way binder call (no shell process, no waiting for a reply),
 * so touch, mouse and keyboard events reach the virtual display in order and fast.
 */
class InputBridge(
    private val binder: () -> IBinder?,
    private val log: (String, String) -> Unit
) {
    companion object {
        const val DESCRIPTOR = "com.kerenpandi.displayvirtual.IDisplayMirrorUserService"
        const val TRANSACTION_INJECT_EVENT = 3
        private const val KIND_MOTION = 0
        private const val KIND_KEY = 1
        /** Keep apps in touch mode so typing doesn't toggle focus highlights (screen flicker). */
        private const val KEY_FLAGS = KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
    }

    @Volatile var displayId = -1
    private var lastErrorAt = 0L
    // Keep Binder serialization off the UI thread. One worker preserves keyboard/mouse event order.
    private val dispatch = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "DisplayVirtual-Input").apply { isDaemon = true }
    }
    private val charMap: KeyCharacterMap? by lazy {
        runCatching { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD) }.getOrNull()
    }

    val ready: Boolean get() = displayId >= 0 && binder()?.isBinderAlive == true

    private val latestHover = java.util.concurrent.atomic.AtomicReference<MotionEvent?>(null)
    private val hoverDrainScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    fun motion(event: MotionEvent) {
        val snapshot = MotionEvent.obtain(event)
        // Hover positions are disposable samples: retain only the newest pending one
        // instead of letting slow Binder dispatch build up visible cursor latency.
        if (event.actionMasked == MotionEvent.ACTION_HOVER_MOVE) {
            latestHover.getAndSet(snapshot)?.recycle()
            scheduleHoverDrain()
        } else {
            enqueue(KIND_MOTION, { parcel, flags -> snapshot.writeToParcel(parcel, flags) }) { snapshot.recycle() }
        }
    }

    private fun scheduleHoverDrain() {
        if (!hoverDrainScheduled.compareAndSet(false, true)) return
        try {
            dispatch.execute {
                try {
                    while (true) {
                        val snapshot = latestHover.getAndSet(null) ?: break
                        try { sendMotionSnapshot(snapshot) } finally { snapshot.recycle() }
                    }
                } finally {
                    hoverDrainScheduled.set(false)
                    if (latestHover.get() != null) scheduleHoverDrain()
                }
            }
        } catch (t: java.util.concurrent.RejectedExecutionException) {
            hoverDrainScheduled.set(false)
            latestHover.getAndSet(null)?.recycle()
        }
    }

    private fun sendMotionSnapshot(snapshot: MotionEvent) {
        val targetDisplay = displayId
        if (targetDisplay < 0) return
        val data = Parcel.obtain()
        try {
            val service = binder()
            if (service == null || !service.isBinderAlive) return
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeInt(targetDisplay)
            data.writeInt(KIND_MOTION)
            snapshot.writeToParcel(data, 0)
            service.transact(TRANSACTION_INJECT_EVENT, data, null, IBinder.FLAG_ONEWAY)
        } catch (t: Throwable) {
            val now = SystemClock.uptimeMillis()
            if (now - lastErrorAt > 2000) {
                lastErrorAt = now
                log("INPUT_ERROR", android.util.Log.getStackTraceString(t))
            }
        } finally {
            data.recycle()
        }
    }
    fun key(event: KeyEvent) {
        val snapshot = KeyEvent(event)
        enqueue(KIND_KEY, { parcel, flags -> snapshot.writeToParcel(parcel, flags) }) { /* KeyEvent has no recycle API. */ }
    }

    fun keyDown(code: Int, meta: Int, downTime: Long, repeat: Int = 0) {
        key(KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, code, repeat, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KEY_FLAGS, InputDevice.SOURCE_KEYBOARD))
    }

    fun keyUp(code: Int, meta: Int, downTime: Long) {
        key(KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KEY_FLAGS, InputDevice.SOURCE_KEYBOARD))
    }

    /** Navigation keys (Back/Home/Recent) routed to the virtual display only. */
    fun pressKey(code: Int) {
        val now = SystemClock.uptimeMillis()
        val flags = KeyEvent.FLAG_KEEP_TOUCH_MODE or KeyEvent.FLAG_VIRTUAL_HARD_KEY
        key(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD))
        key(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD))
    }

    /** Types a character (symbols included) using the virtual keyboard map. */
    fun typeChar(c: Char) {
        val events = charMap?.getEvents(charArrayOf(c)) ?: return
        events.forEach { key(KeyEvent.changeFlags(it, it.flags or KEY_FLAGS)) }
    }

    private fun enqueue(kind: Int, write: (Parcel, Int) -> Unit, dispose: () -> Unit) {
        val targetDisplay = displayId
        if (targetDisplay < 0) { dispose(); return }
        try {
            dispatch.execute {
                val data = Parcel.obtain()
                try {
                    val service = binder()
                    if (service == null || !service.isBinderAlive) return@execute
                    data.writeInterfaceToken(DESCRIPTOR)
                    data.writeInt(targetDisplay)
                    data.writeInt(kind)
                    write(data, 0)
                    service.transact(TRANSACTION_INJECT_EVENT, data, null, IBinder.FLAG_ONEWAY)
                } catch (t: Throwable) {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastErrorAt > 2000) {
                        lastErrorAt = now
                        log("INPUT_ERROR", android.util.Log.getStackTraceString(t))
                    }
                } finally {
                    data.recycle()
                    dispose()
                }
            }
        } catch (t: java.util.concurrent.RejectedExecutionException) {
            dispose()
        }
    }
}

/** Virtual laptop mouse: cursor position, buttons, hover, drag and wheel scroll. */
class VirtualMouse(private val bridge: InputBridge) {
    // Position updates are coalesced per touch batch (one event per input frame) and
    // sent immediately on flush(): no timer delay between finger and cursor.
    @Volatile private var moveDirty = false
    var x = 540f
    var y = 540f
    var width = 1080
    var height = 1080
    private var buttons = 0
    private var downTime = 0L
    private val actionButtonSetter by lazy {
        runCatching {
            MotionEvent::class.java.getMethod("setActionButton", Int::class.javaPrimitiveType)
        }.getOrNull()
    }

    val pressed: Boolean get() = buttons != 0

    @Synchronized
    fun setDisplayBounds(newWidth: Int, newHeight: Int, resetPosition: Boolean = false) {
        width = newWidth.coerceAtLeast(1)
        height = newHeight.coerceAtLeast(1)
        x = if (resetPosition) width / 2f else x.coerceIn(0f, (width - 1).toFloat())
        y = if (resetPosition) height / 2f else y.coerceIn(0f, (height - 1).toFloat())
        moveDirty = false
    }

    fun moveBy(dx: Float, dy: Float) {
        x = (x + dx).coerceIn(0f, (width - 1).toFloat())
        y = (y + dy).coerceIn(0f, (height - 1).toFloat())
        moveDirty = true
    }

    /** Emit the latest cursor position now (called once per touch batch). */
    fun flush() = flushPendingMove()

    private fun flushPendingMove() {
        if (moveDirty) {
            moveDirty = false
            emit(if (buttons != 0) MotionEvent.ACTION_MOVE else MotionEvent.ACTION_HOVER_MOVE)
        }
    }

    fun press(button: Int) {
        flushPendingMove()
        if (buttons and button != 0) return
        val first = buttons == 0
        if (first) downTime = SystemClock.uptimeMillis()
        buttons = buttons or button
        if (first) emit(MotionEvent.ACTION_DOWN)
        emit(MotionEvent.ACTION_BUTTON_PRESS, actionButton = button)
    }

    fun release(button: Int) {
        flushPendingMove()
        if (buttons and button == 0) return
        buttons = buttons and button.inv()
        emit(MotionEvent.ACTION_BUTTON_RELEASE, actionButton = button)
        if (buttons == 0) {
            emit(MotionEvent.ACTION_UP)
            emit(MotionEvent.ACTION_HOVER_MOVE)
        }
    }

    fun click(button: Int) { press(button); release(button) }

    fun releaseAll() {
        listOf(MotionEvent.BUTTON_PRIMARY, MotionEvent.BUTTON_SECONDARY, MotionEvent.BUTTON_TERTIARY)
            .forEach { release(it) }
    }

    fun scroll(vertical: Float, horizontal: Float) {
        flushPendingMove()
        if (vertical == 0f && horizontal == 0f) return
        emit(MotionEvent.ACTION_SCROLL, vScroll = vertical, hScroll = horizontal)
    }

    private fun emit(action: Int, actionButton: Int = 0, vScroll: Float = 0f, hScroll: Float = 0f) {
        if (!bridge.ready) return
        // BUTTON_PRESS/RELEASE need an action button; skip them where the hidden setter is missing.
        if (actionButton != 0 && actionButtonSetter == null) return
        val now = SystemClock.uptimeMillis()
        val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = this@VirtualMouse.x
            this.y = this@VirtualMouse.y
            pressure = if (buttons != 0) 1f else 0f
            size = 1f
            if (vScroll != 0f) setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
            if (hScroll != 0f) setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll)
        }
        val isButtonGesture = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE ||
            action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_BUTTON_PRESS ||
            action == MotionEvent.ACTION_BUTTON_RELEASE
        val event = MotionEvent.obtain(
            if (isButtonGesture) downTime else now, now, action, 1, arrayOf(props), arrayOf(coords),
            0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0
        )
        try {
            if (actionButton != 0) runCatching { actionButtonSetter?.invoke(event, actionButton) }
            bridge.motion(event)
        } finally {
            event.recycle()
        }
    }
}
