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
        if (code != TRANSACTION_MIRROR_DISPLAY) return super.onTransact(code, data, reply, flags)

        data.enforceInterface(DESCRIPTOR)
        val displayId = data.readInt()
        try {
            val surface = createWmsMirror(displayId)
            reply?.writeNoException()
            reply?.writeInt(1)
            reply?.writeTypedObject(surface, 0)
        } catch (t: Throwable) {
            reply?.writeNoException()
            reply?.writeInt(0)
            reply?.writeString(android.util.Log.getStackTraceString(t.cause ?: t))
        }
        return true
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
