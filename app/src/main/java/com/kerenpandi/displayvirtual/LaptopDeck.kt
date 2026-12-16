package com.kerenpandi.displayvirtual

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Laptop-style input deck: a precision touchpad (with physical-like L/R buttons)
 * and a full keyboard. Everything is injected through [InputBridge] in real time.
 */
class LaptopDeck(
    private val context: Context,
    private val bridge: InputBridge,
    private val mouse: VirtualMouse,
    /** display px per touchpad px (roughly display width / preview width) */
    private val displayScale: () -> Float,
    private val onCursorChanged: () -> Unit,
    private val onNotReady: () -> Unit
) {
    private val density = context.resources.displayMetrics.density
    private val portraitLayout = context.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
    private fun dp(v: Float) = v * density
    private fun dpi(v: Int) = (v * density).toInt()
    private val handler = Handler(Looper.getMainLooper())

    // ---- Colours (dark laptop deck) ----
    private val deckColor = Color.rgb(16, 20, 28)
    private val keyFace = Color.rgb(46, 53, 66)
    private val keyFacePressed = Color.rgb(78, 88, 108)
    private val modFace = Color.rgb(32, 38, 49)
    private val accent = Color.rgb(59, 130, 246)
    private val keyShadow = Color.rgb(8, 10, 15)
    private val keyText = Color.rgb(236, 240, 247)

    // ---- Keyboard state ----
    private var shift = 0 // 0 off, 1 one-shot, 2 caps lock
    private var lastShiftTap = 0L
    private var ctrl = false
    private var alt = false
    private var symbols = false
    private lateinit var keyboardBox: LinearLayout
    private val repeatable = setOf(KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_SPACE,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)

    fun buildTouchpad(): View {
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val pad = TextView(context).apply {
            text = "Geser: kursor  •  Ketuk: klik  •  2 jari: scroll / klik kanan\nKetuk 2× lalu tahan: drag"
            gravity = Gravity.CENTER
            textSize = 10f
            setTextColor(Color.argb(90, 220, 230, 245))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.rgb(40, 47, 60), Color.rgb(32, 38, 50))).apply {
                cornerRadii = floatArrayOf(dp(16f), dp(16f), dp(16f), dp(16f), dp(4f), dp(4f), dp(4f), dp(4f))
                setStroke(dpi(1), Color.rgb(62, 72, 90))
            }
            setOnTouchListener(TouchpadGestures())
        }
        box.addView(pad, LinearLayout.LayoutParams(-1, dpi(if (portraitLayout) 112 else 100)))
        val buttons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(mouseButton("", MotionEvent.BUTTON_PRIMARY, left = true),
            LinearLayout.LayoutParams(0, dpi(30), 1f).apply { topMargin = dpi(3); marginEnd = dpi(2) })
        buttons.addView(mouseButton("", MotionEvent.BUTTON_SECONDARY, left = false),
            LinearLayout.LayoutParams(0, dpi(30), 1f).apply { topMargin = dpi(3); marginStart = dpi(2) })
        box.addView(buttons)
        return box
    }

    private fun mouseButton(label: String, button: Int, left: Boolean): View = TextView(context).apply {
        text = label
        val r = dp(4f); val big = dp(16f)
        val radii = if (left) floatArrayOf(r, r, r, r, r, r, big, big) else floatArrayOf(r, r, r, r, big, big, r, r)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply { cornerRadii = radii; setColor(keyFacePressed) })
            addState(intArrayOf(), GradientDrawable().apply { cornerRadii = radii; setColor(Color.rgb(36, 42, 55)); setStroke(dpi(1), Color.rgb(58, 68, 86)) })
        }
        setOnTouchListener { v, e ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            if (!bridge.ready) { if (e.actionMasked == MotionEvent.ACTION_DOWN) onNotReady(); return@setOnTouchListener true }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.isPressed = true; v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); mouse.press(button); onCursorChanged() }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; mouse.release(button) }
            }
            true
        }
    }

    /** Laptop touchpad: pointer acceleration, tap-to-click, 2-finger scroll / right-click, tap-tap-drag. */
    private inner class TouchpadGestures : View.OnTouchListener {
        private var lastX = 0f
        private var lastY = 0f
        private var lastTime = 0L
        private var startX = 0f
        private var startY = 0f
        private var downAt = 0L
        private var maxPointers = 1
        private var moved = false
        private var lastTapUp = 0L
        private var dragging = false
        private var scrollV = 0f
        private var scrollH = 0f
        private val slop = dp(7f)

        private fun centroid(e: MotionEvent, skip: Int = -1): Pair<Float, Float> {
            var sx = 0f; var sy = 0f; var n = 0
            for (i in 0 until e.pointerCount) {
                if (i == skip) continue
                sx += e.getX(i); sy += e.getY(i); n++
            }
            return if (n == 0) e.x to e.y else (sx / n) to (sy / n)
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            v.parent?.requestDisallowInterceptTouchEvent(true)
            if (!bridge.ready) {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) onNotReady()
                return true
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = e.x; lastY = e.y; startX = e.x; startY = e.y
                    lastTime = e.eventTime; downAt = e.eventTime
                    maxPointers = 1; moved = false; scrollV = 0f; scrollH = 0f
                    if (e.eventTime - lastTapUp < 260) {
                        dragging = true
                        mouse.press(MotionEvent.BUTTON_PRIMARY)
                    }
                    onCursorChanged()
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    maxPointers = maxOf(maxPointers, e.pointerCount)
                    val (cx, cy) = centroid(e)
                    lastX = cx; lastY = cy; startX = cx; startY = cy
                }
                MotionEvent.ACTION_MOVE -> {
                    if (e.pointerCount >= 2) {
                        val (cx, cy) = centroid(e)
                        val dx = cx - lastX; val dy = cy - lastY
                        lastX = cx; lastY = cy
                        if (hypot(cx - startX, cy - startY) > slop) moved = true
                        if (moved && !dragging) {
                            // natural scrolling, like a laptop touchpad
                            scrollV += dy / dp(28f)
                            scrollH -= dx / dp(28f)
                            if (abs(scrollV) >= 0.05f || abs(scrollH) >= 0.05f) {
                                mouse.scroll(scrollV, scrollH)
                                scrollV = 0f; scrollH = 0f
                            }
                        }
                    } else {
                        val dx = e.x - lastX; val dy = e.y - lastY
                        val dt = (e.eventTime - lastTime).coerceAtLeast(1L)
                        lastX = e.x; lastY = e.y; lastTime = e.eventTime
                        if (!moved && hypot(e.x - startX, e.y - startY) > slop) moved = true
                        // pointer acceleration: slow = precise, fast = covers the whole screen
                        val speed = hypot(dx, dy) / density / dt // dp per ms
                        val accel = 1.0f + 2.2f * ((speed - 0.08f) / 1.1f).coerceIn(0f, 1f)
                        val gain = accel * displayScale()
                        if (dx != 0f || dy != 0f) {
                            mouse.moveBy(dx * gain, dy * gain)
                            onCursorChanged()
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val (cx, cy) = centroid(e, skip = e.actionIndex)
                    lastX = cx; lastY = cy; lastTime = e.eventTime
                }
                MotionEvent.ACTION_UP -> {
                    val duration = e.eventTime - downAt
                    when {
                        dragging -> {
                            mouse.release(MotionEvent.BUTTON_PRIMARY)
                            dragging = false; lastTapUp = 0L
                        }
                        !moved && duration < 230 && maxPointers >= 2 -> {
                            mouse.click(MotionEvent.BUTTON_SECONDARY); lastTapUp = 0L
                            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        }
                        !moved && duration < 230 -> {
                            mouse.click(MotionEvent.BUTTON_PRIMARY); lastTapUp = e.eventTime
                        }
                        else -> lastTapUp = 0L
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) { mouse.release(MotionEvent.BUTTON_PRIMARY); dragging = false }
                }
            }
            return true
        }
    }

    // ------------------------------------------------------------------ keyboard

    fun buildKeyboard(): View {
        keyboardBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(if (portraitLayout) 1 else 4), dpi(6), dpi(if (portraitLayout) 1 else 4), dpi(6))
            background = GradientDrawable().apply { setColor(deckColor); cornerRadius = dp(14f) }
        }
        renderKeyboard()
        return keyboardBox
    }

    private data class Key(
        val label: String,
        val code: Int = 0,
        val char: Char? = null,
        val weight: Float = 1f,
        val modifier: Boolean = false,
        val action: (() -> Unit)? = null
    )

    private fun letter(c: Char) = Key(c.toString(), KeyEvent.keyCodeFromString("KEYCODE_" + c.uppercaseChar()))

    private fun renderKeyboard() {
        keyboardBox.removeAllViews()
        val rows = ArrayList<List<Key>>()
        if (!symbols) {
            rows += "1234567890".map { Key(it.toString(), KeyEvent.KEYCODE_0 + (it - '0')) }
            rows += "qwertyuiop".map(::letter)
            rows += listOf(Key("", weight = .5f)) + "asdfghjkl".map(::letter) + listOf(Key("", weight = .5f))
            rows += listOf(Key("⇧", weight = 1.5f, modifier = true) { toggleShift() }) +
                "zxcvbnm".map(::letter) +
                listOf(Key("⌫", KeyEvent.KEYCODE_DEL, weight = 1.5f, modifier = true))
        } else {
            rows += "!@#$%^&*()".map { Key(it.toString(), char = it) }
            rows += "-_=+[]{}\\|".map { Key(it.toString(), char = it) }
            rows += listOf(Key("Esc", KeyEvent.KEYCODE_ESCAPE, modifier = true)) +
                ";:'\"/?<>".map { Key(it.toString(), char = it) } +
                listOf(Key("Tab", KeyEvent.KEYCODE_TAB, modifier = true))
            rows += listOf(Key("`", char = '`'), Key("~", char = '~'), Key(",", char = ','), Key(".", char = '.'),
                Key("Home", KeyEvent.KEYCODE_MOVE_HOME, modifier = true), Key("End", KeyEvent.KEYCODE_MOVE_END, modifier = true),
                Key("Del", KeyEvent.KEYCODE_FORWARD_DEL, modifier = true),
                Key("⌫", KeyEvent.KEYCODE_DEL, weight = 1.5f, modifier = true))
        }
        rows += listOf(
            Key(if (symbols) "ABC" else "?123", weight = 1.3f, modifier = true) { symbols = !symbols; renderKeyboard() },
            Key("Ctrl", weight = 1.1f, modifier = true) { ctrl = !ctrl; renderKeyboard() },
            Key("Alt", weight = 1f, modifier = true) { alt = !alt; renderKeyboard() },
            Key("", KeyEvent.KEYCODE_SPACE, weight = 3.6f),
            Key("←", KeyEvent.KEYCODE_DPAD_LEFT, weight = .85f, modifier = true),
            Key("↑", KeyEvent.KEYCODE_DPAD_UP, weight = .85f, modifier = true),
            Key("↓", KeyEvent.KEYCODE_DPAD_DOWN, weight = .85f, modifier = true),
            Key("→", KeyEvent.KEYCODE_DPAD_RIGHT, weight = .85f, modifier = true),
            Key("↵", KeyEvent.KEYCODE_ENTER, weight = 1.4f, modifier = true)
        )
        rows.forEach { row ->
            val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row.forEach { key ->
                val keyHeight = if (portraitLayout) 40 else 37
                val keyGap = if (portraitLayout) 1 else 2
                val lp = LinearLayout.LayoutParams(0, dpi(keyHeight), key.weight).apply {
                    setMargins(dpi(keyGap), dpi(2), dpi(keyGap), dpi(2))
                }
                if (key.label.isEmpty() && key.code == 0) line.addView(View(context), lp) else line.addView(keyView(key), lp)
            }
            keyboardBox.addView(line)
        }
    }

    private fun keyBackground(face: Int, pressed: Int): StateListDrawable {
        fun layer(color: Int, stroke: Int?): LayerDrawable {
            val shadow = GradientDrawable().apply { setColor(keyShadow); cornerRadius = dp(7f) }
            val top = GradientDrawable().apply {
                setColor(color); cornerRadius = dp(7f)
                if (stroke != null) setStroke(dpi(1), stroke)
            }
            return LayerDrawable(arrayOf(shadow, top)).apply { setLayerInset(1, 0, 0, 0, dpi(2)) }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), layer(pressed, null))
            addState(intArrayOf(), layer(face, null))
        }
    }

    private fun keyView(key: Key): TextView {
        val active = (key.label == "⇧" && shift > 0) || (key.label == "Ctrl" && ctrl) || (key.label == "Alt" && alt)
        val upper = shift > 0 && key.label.length == 1 && key.label[0].isLetter()
        return TextView(context).apply {
            text = when {
                key.label == "⇧" && shift == 2 -> "⇪"
                upper -> key.label.uppercase()
                else -> key.label
            }
            gravity = Gravity.CENTER
            includeFontPadding = false
            textSize = if (key.label.length > 1) 12f else 17f
            typeface = if (key.modifier) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setTextColor(if (active) Color.WHITE else if (key.modifier) Color.rgb(190, 200, 218) else keyText)
            background = if (active) keyBackground(accent, Color.rgb(96, 160, 255))
                else keyBackground(if (key.modifier) modFace else keyFace, keyFacePressed)
            setOnTouchListener(KeyTouch(key))
        }
    }

    private inner class KeyTouch(private val key: Key) : View.OnTouchListener {
        private var downTime = 0L
        private var repeats = 0
        private var meta = 0
        private val repeater = object : Runnable {
            override fun run() {
                repeats++
                bridge.keyDown(key.code, meta, downTime, repeats)
                handler.postDelayed(this, 45)
            }
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            v.parent?.requestDisallowInterceptTouchEvent(true)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (key.action != null) return true
                    if (!bridge.ready) { onNotReady(); return true }
                    downTime = SystemClock.uptimeMillis()
                    repeats = 0
                    if (key.char != null) {
                        bridge.typeChar(key.char)
                    } else if (key.code != 0) {
                        meta = currentMeta()
                        bridge.keyDown(key.code, meta, downTime)
                        if (key.code in repeatable) handler.postDelayed(repeater, 380)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    handler.removeCallbacks(repeater)
                    if (key.action != null) {
                        if (e.actionMasked == MotionEvent.ACTION_UP) handler.post { key.action.invoke() }
                        return true
                    }
                    if (key.char == null && key.code != 0 && bridge.ready) bridge.keyUp(key.code, meta, downTime)
                    handler.post { consumeOneShotModifiers() }
                }
            }
            return true
        }
    }

    private fun currentMeta(): Int {
        var m = 0
        if (shift > 0) m = m or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (shift == 2) m = m or KeyEvent.META_CAPS_LOCK_ON
        if (ctrl) m = m or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (alt) m = m or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        return m
    }

    private fun toggleShift() {
        val now = SystemClock.uptimeMillis()
        shift = when {
            shift == 1 && now - lastShiftTap < 350 -> 2
            shift == 0 -> 1
            else -> 0
        }
        lastShiftTap = now
        renderKeyboard()
    }

    private fun consumeOneShotModifiers() {
        if (shift == 1 || ctrl || alt) {
            if (shift == 1) shift = 0
            ctrl = false; alt = false
            renderKeyboard()
        }
    }

    @Suppress("unused")
    private fun spacer(): View = FrameLayout(context)
}
