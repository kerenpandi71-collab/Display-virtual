package com.kerenpandi.displayvirtual

import android.os.IBinder
import android.os.Parcel
import android.view.SurfaceControl
import android.view.SurfaceView

/**
 * Requests the privileged WMS mirror from the Shizuku UserService (shell UID),
 * then attaches the returned SurfaceControl leash to this app's SurfaceView.
 */
class DisplayMirrorController(private val log: (String, String) -> Unit) {
    companion object {
        private const val DESCRIPTOR = "com.kerenpandi.displayvirtual.IDisplayMirrorUserService"
        private const val TRANSACTION_MIRROR_DISPLAY = 1
    }

    private var mirror: SurfaceControl? = null

    fun attach(displayId: Int, target: SurfaceView, userService: IBinder): Boolean {
        release()
        var leash: SurfaceControl? = null
        return try {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeInt(displayId)
                if (!userService.transact(TRANSACTION_MIRROR_DISPLAY, data, reply, 0)) {
                    error("UserService tidak menerima permintaan mirror")
                }
                reply.readException()
                if (reply.readInt() != 1) {
                    error(reply.readString() ?: "WindowManagerService menolak mirror display")
                }
                leash = reply.readTypedObject(SurfaceControl.CREATOR)
                    ?: error("UserService mengembalikan SurfaceControl kosong")
            } finally {
                data.recycle()
                reply.recycle()
            }

            val transaction = SurfaceControl.Transaction()
            invokeTransaction(transaction, "reparent", leash, target.surfaceControl)
            invokeTransaction(transaction, "show", leash)
            invokeTransaction(transaction, "apply")
            mirror = leash
            log("MIRROR", "Mirror WMS terpasang melalui Shizuku UserService; displayId=$displayId")
            true
        } catch (t: Throwable) {
            leash?.let { runCatching { invokeRelease(it) } }
            val cause = t.cause ?: t
            log("MIRROR_ERROR", android.util.Log.getStackTraceString(cause))
            false
        }
    }

    fun isAttached(): Boolean = mirror != null

    fun release() {
        val leash = mirror ?: return
        try {
            val transaction = SurfaceControl.Transaction()
            invokeTransaction(transaction, "remove", leash)
            invokeTransaction(transaction, "apply")
            invokeRelease(leash)
            log("MIRROR", "Leash mirror dilepas")
        } catch (t: Throwable) {
            log("MIRROR_RELEASE_ERROR", android.util.Log.getStackTraceString(t.cause ?: t))
        } finally {
            mirror = null
        }
    }

    private fun invokeRelease(surface: SurfaceControl) {
        surface.javaClass.getMethod("release").invoke(surface)
    }

    private fun invokeTransaction(
        transaction: SurfaceControl.Transaction,
        methodName: String,
        vararg args: Any
    ) {
        val method = transaction.javaClass.methods.firstOrNull {
            it.name == methodName && it.parameterTypes.size == args.size &&
                it.parameterTypes.indices.all { index ->
                    it.parameterTypes[index].isAssignableFrom(args[index].javaClass) ||
                        (it.parameterTypes[index].isPrimitive && args[index] is Int)
                }
        } ?: transaction.javaClass.declaredMethods.firstOrNull {
            it.name == methodName && it.parameterTypes.size == args.size
        } ?: error("SurfaceControl.Transaction.$methodName tidak tersedia")
        method.isAccessible = true
        method.invoke(transaction, *args)
    }
}
