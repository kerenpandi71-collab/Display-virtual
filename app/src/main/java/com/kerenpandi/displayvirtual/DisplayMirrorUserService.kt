package com.kerenpandi.displayvirtual

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.view.SurfaceControl

/**
 * Runs inside Shizuku's privileged UserService process (normally shell UID).
 * WindowManagerService checks READ_FRAME_BUFFER on the calling identity.
 */
class DisplayMirrorUserService : Binder() {
    companion object {
        private const val DESCRIPTOR = "com.kerenpandi.displayvirtual.IDisplayMirrorUserService"
        private const val TRANSACTION_MIRROR_DISPLAY = 1
        private const val TRANSACTION_INJECT_TOUCH = 2
        private const val TRANSACTION_INJECT_EVENT = 3
        private const val TRANSACTION_SET_DISPLAY_IME_POLICY = 4
        private const val TRANSACTION_CLEAR_DISPLAY_TASKS = 5
        private const val TRANSACTION_DESTROY = 16777115
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) {
            reply?.writeString(DESCRIPTOR)
            return true
        }
        if (code == TRANSACTION_DESTROY) {
            Thread {
                try { System.exit(0) } catch (_: Throwable) {}
            }.start()
            return true
        }
        if (code == TRANSACTION_INJECT_EVENT) {
            data.enforceInterface(DESCRIPTOR)
            runCatching {
                val displayId = data.readInt()
                val event: android.view.InputEvent = if (data.readInt() == 0) {
                    android.view.MotionEvent.CREATOR.createFromParcel(data)
                } else {
                    android.view.KeyEvent.CREATOR.createFromParcel(data)
                }
                injectEvent(event, displayId)
            }.onFailure { android.util.Log.w("DisplayVirtual", "inject failed", it) }
            return true
        }
        if (code == TRANSACTION_CLEAR_DISPLAY_TASKS) {
            data.enforceInterface(DESCRIPTOR)
            val removed = runCatching { clearDisplayTasks(data.readInt()) }
                .onFailure { android.util.Log.w("DisplayVirtual", "clear tasks failed", it) }
            reply?.writeNoException()
            reply?.writeInt(removed.getOrDefault(-1))
            reply?.writeString(removed.exceptionOrNull()?.let { android.util.Log.getStackTraceString(it.cause ?: it) } ?: "")
            return true
        }
        if (code == TRANSACTION_SET_DISPLAY_IME_POLICY) {
            data.enforceInterface(DESCRIPTOR)
            try {
                val displayId = data.readInt()
                val policy = data.readInt()
                setDisplayImePolicy(displayId, policy)
                reply?.writeNoException()
            } catch (t: Throwable) {
                reply?.writeException(t as? Exception ?: RuntimeException(t))
            }
            return true
        }
        if (code != TRANSACTION_MIRROR_DISPLAY && code != TRANSACTION_INJECT_TOUCH) {
            return super.onTransact(code, data, reply, flags)
        }

        data.enforceInterface(DESCRIPTOR)
        try {
            if (code == TRANSACTION_MIRROR_DISPLAY) {
                val displayId = data.readInt()
                val surface = createWmsMirror(displayId)
                reply?.writeNoException()
                reply?.writeInt(1)
                reply?.writeTypedObject(surface, 0)
                // The app now holds its own handle; drop ours later so mirror layers
                // don't pile up in SurfaceFlinger every time the preview is re-attached.
                Thread {
                    try { Thread.sleep(3000) } catch (_: InterruptedException) {}
                    runCatching { surface.javaClass.getMethod("release").invoke(surface) }
                }.start()
            } else {
                val displayId = data.readInt()
                val downTime = data.readLong()
                val eventTime = data.readLong()
                val action = data.readInt()
                val x = data.readFloat()
                val y = data.readFloat()
                injectTouch(displayId, downTime, eventTime, action, x, y)
                reply?.writeNoException()
                reply?.writeInt(1)
            }
        } catch (t: Throwable) {
            reply?.writeNoException()
            reply?.writeInt(0)
            reply?.writeString(android.util.Log.getStackTraceString(t.cause ?: t))
        }
        return true
    }

    private fun injectTouch(
        displayId: Int,
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float
    ) {
        val event = android.view.MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        try {
            event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)
            event.javaClass.methods.firstOrNull {
                it.name == "setDisplayId" && it.parameterTypes.size == 1
            }?.invoke(event, displayId)
            val managerClass = Class.forName("android.hardware.input.InputManager")
            val manager = managerClass.getDeclaredMethod("getInstance").apply { isAccessible = true }.invoke(null)
            val inject = managerClass.getDeclaredMethod(
                "injectInputEvent",
                android.view.InputEvent::class.java,
                Int::class.javaPrimitiveType
            ).apply { isAccessible = true }
            val accepted = inject.invoke(manager, event, 0) as? Boolean ?: false
            if (!accepted) error("InputManager menolak MotionEvent untuk displayId=$displayId")
        } finally {
            event.recycle()
        }
    }

    private val injector: Pair<Any, java.lang.reflect.Method> by lazy {
        val candidates = listOf("android.hardware.input.InputManagerGlobal", "android.hardware.input.InputManager")
        var lastError: Throwable? = null
        for (name in candidates) {
            try {
                val cls = Class.forName(name)
                val instance = cls.getDeclaredMethod("getInstance").apply { isAccessible = true }.invoke(null)
                    ?: continue
                val method = cls.getDeclaredMethod(
                    "injectInputEvent",
                    android.view.InputEvent::class.java,
                    Int::class.javaPrimitiveType
                ).apply { isAccessible = true }
                return@lazy instance to method
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException("injectInputEvent tidak tersedia", lastError)
    }
    private val displayIdSetters = HashMap<Class<*>, java.lang.reflect.Method>()

    private fun findDisplayIdSetter(type: Class<*>): java.lang.reflect.Method {
        var current: Class<*>? = type
        while (current != null) {
            val found = current.declaredMethods.firstOrNull {
                it.name == "setDisplayId" && it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
            }
            if (found != null) return found.apply { isAccessible = true }
            current = current.superclass
        }
        val base = android.view.InputEvent::class.java.declaredMethods.firstOrNull {
            it.name == "setDisplayId" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        return base?.apply { isAccessible = true }
            ?: throw NoSuchMethodException("InputEvent.setDisplayId tidak tersedia untuk ${type.name}")
    }

    private fun injectEvent(event: android.view.InputEvent, displayId: Int) {
        try {
            require(displayId >= 0) { "displayId tidak valid: $displayId" }
            val setter = synchronized(displayIdSetters) {
                displayIdSetters.getOrPut(event.javaClass) { findDisplayIdSetter(event.javaClass) }
            }
            setter.invoke(event, displayId)
            val getter = runCatching {
                android.view.InputEvent::class.java.getDeclaredMethod("getDisplayId").apply { isAccessible = true }
            }.getOrNull()
            val actualDisplay = getter?.invoke(event) as? Int
            if (actualDisplay != null && actualDisplay != displayId) {
                error("Input display mismatch: target=$displayId actual=$actualDisplay")
            }
            val (manager, inject) = injector
            // Never inject to the default display when explicit virtual-display routing failed.
            val accepted = inject.invoke(manager, event, 0) as? Boolean ?: false
            if (!accepted) error("InputManager menolak event untuk displayId=$displayId")
            android.util.Log.v("DisplayVirtual", "input routed display=$displayId type=${event.javaClass.simpleName}")
        } catch (t: Throwable) {
            android.util.Log.e("DisplayVirtual", "input ditahan; routing display=$displayId gagal", t)
        } finally {
            if (event is android.view.MotionEvent) event.recycle()
        }
    }

    /**
     * Removes every app task on the overlay display BEFORE the display is resized or removed.
     * Leaving tasks there makes WindowManager move them while SystemUI's window-decoration code
     * still points at the vanished display (NullPointerException in wmshell -> SystemUI crash /
     * soft reboot loops).
     */
    private fun clearDisplayTasks(displayId: Int): Int {
        val atm = Class.forName("android.app.ActivityTaskManager").getDeclaredMethod("getService")
            .apply { isAccessible = true }.invoke(null) ?: error("IActivityTaskManager null")
        val api = Class.forName("android.app.IActivityTaskManager")
        val list = runCatching {
            api.getDeclaredMethod("getAllRootTaskInfosOnDisplay", Int::class.javaPrimitiveType).invoke(atm, displayId)
        }.recoverCatching {
            api.getDeclaredMethod("getAllStackInfosOnDisplay", Int::class.javaPrimitiveType).invoke(atm, displayId)
        }.getOrThrow() as? List<*> ?: return 0
        val removeTask = api.getDeclaredMethod("removeTask", Int::class.javaPrimitiveType)
        var removed = 0
        for (info in list) {
            if (info == null) continue
            val ids = ArrayList<Int>()
            runCatching { (info.javaClass.getField("childTaskIds").get(info) as? IntArray)?.forEach { ids += it } }
            runCatching { ids += info.javaClass.getField("taskId").getInt(info) }
            runCatching { (info.javaClass.getField("taskIds").get(info) as? IntArray)?.forEach { ids += it } }
            for (id in ids.distinct()) {
                if (runCatching { removeTask.invoke(atm, id) as? Boolean }.getOrNull() == true) removed++
            }
        }
        android.util.Log.i("DisplayVirtual", "clearDisplayTasks display=$displayId removed=$removed")
        return removed
    }

    private fun setDisplayImePolicy(displayId: Int, policy: Int) {
        val serviceManager = Class.forName("android.os.ServiceManager")
        val getService = serviceManager.getDeclaredMethod("getService", String::class.java)
        val windowBinder = getService.invoke(null, "window") as? IBinder
            ?: error("Binder WindowManagerService tidak ditemukan untuk kebijakan IME")
        val stub = Class.forName("android.view.IWindowManager\$Stub")
        val asInterface = stub.getDeclaredMethod("asInterface", IBinder::class.java)
        val windowManager = asInterface.invoke(null, windowBinder)
            ?: error("IWindowManager tidak tersedia untuk kebijakan IME")
        val api = Class.forName("android.view.IWindowManager")
        val method = api.getDeclaredMethod(
            "setDisplayImePolicy",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        )
        method.invoke(windowManager, displayId, policy)
        android.util.Log.i("DisplayVirtual", "Display IME policy=$policy diterapkan pada displayId=$displayId")
    }

    private fun createWmsMirror(displayId: Int): SurfaceControl {
        val serviceManager = Class.forName("android.os.ServiceManager")
        val getService = serviceManager.getDeclaredMethod("getService", String::class.java)
        val windowBinder = getService.invoke(null, "window") as? IBinder
            ?: error("Binder WindowManagerService tidak ditemukan")

        val stub = Class.forName("android.view.IWindowManager\$Stub")
        val asInterface = stub.getDeclaredMethod("asInterface", IBinder::class.java)
        val windowManager = asInterface.invoke(null, windowBinder)
            ?: error("IWindowManager.asInterface menghasilkan null")

        val api = Class.forName("android.view.IWindowManager")
        val mirrorMethod = api.getDeclaredMethod(
            "mirrorDisplay",
            Int::class.javaPrimitiveType,
            SurfaceControl::class.java
        )
        val surface = SurfaceControl::class.java.getDeclaredConstructor().newInstance()
        val accepted = mirrorMethod.invoke(windowManager, displayId, surface) as? Boolean ?: false
        if (!accepted) {
            runCatching { surface.javaClass.getMethod("release").invoke(surface) }
            error("WindowManagerService tidak menemukan displayId=$displayId")
        }
        return surface
    }
}
