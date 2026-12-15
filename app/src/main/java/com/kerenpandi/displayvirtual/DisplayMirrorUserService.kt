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
