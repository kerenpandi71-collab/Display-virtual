package com.kerenpandi.displayvirtual

import android.os.IBinder
import android.os.Parcel
import android.view.SurfaceControl
import android.view.SurfaceView

/**
 * Mirrors the complete virtual display and fits its full bounds into the preview.
 * The WMS mirror is created by the Shizuku shell UserService.
 */
class DisplayMirrorController(private val log: (String, String) -> Unit) {
    companion object {
        private const val DESCRIPTOR = "com.kerenpandi.displayvirtual.IDisplayMirrorUserService"
        private const val TRANSACTION_MIRROR_DISPLAY = 1
    }

    private var mirror: SurfaceControl? = null

    fun attach(
        displayId: Int,
        target: SurfaceView,
        userService: IBinder,
        sourceWidth: Int,
        sourceHeight: Int,
        fillWidth: Boolean = false
    ): Boolean {
        release()
        var leash: SurfaceControl? = null
        return try {
            require(sourceWidth > 0 && sourceHeight > 0) { "Ukuran sumber display tidak valid: ${sourceWidth}x${sourceHeight}" }
            require(target.width > 0 && target.height > 0) { "Ukuran SurfaceView belum siap: ${target.width}x${target.height}" }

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

            applyGeometry(leash!!, target, sourceWidth, sourceHeight, fillWidth, reparent = true)
            mirror = leash
            log("MIRROR", "Mirror terpasang; displayId=$displayId source=${sourceWidth}x$sourceHeight target=${target.width}x${target.height}")
            true
        } catch (t: Throwable) {
            leash?.let { runCatching { invokeRelease(it) } }
            val cause = t.cause ?: t
            log("MIRROR_ERROR", android.util.Log.getStackTraceString(cause))
            false
        }
    }

    fun isAttached(): Boolean = mirror != null

    /** Re-fit the existing mirror after the preview was resized/rotated (no new mirror needed). */
    fun relayout(target: SurfaceView, sourceWidth: Int, sourceHeight: Int, fillWidth: Boolean) {
        val leash = mirror ?: return
        if (target.width <= 0 || target.height <= 0) return
        runCatching { applyGeometry(leash, target, sourceWidth, sourceHeight, fillWidth, reparent = false) }
            .onFailure { log("MIRROR_ERROR", android.util.Log.getStackTraceString(it.cause ?: it)) }
    }

    private fun applyGeometry(
        leash: SurfaceControl, target: SurfaceView, sourceWidth: Int, sourceHeight: Int,
        fillWidth: Boolean, reparent: Boolean
    ) {
        val widthScale = target.width.toFloat() / sourceWidth.toFloat()
        val heightScale = target.height.toFloat() / sourceHeight.toFloat()
        val scale = if (fillWidth) maxOf(widthScale, heightScale) else minOf(widthScale, heightScale)
        val left = (target.width - sourceWidth * scale) / 2f
        val top = (target.height - sourceHeight * scale) / 2f
        val transaction = SurfaceControl.Transaction()
        if (reparent) invokeTransaction(transaction, "reparent", leash, target.surfaceControl)
        invokeTransaction(transaction, "setMatrix", leash, scale, 0f, 0f, scale)
        invokeTransaction(transaction, "setPosition", leash, left, top)
        if (reparent) invokeTransaction(transaction, "show", leash)
        invokeTransaction(transaction, "apply")
    }

    fun release() {
        val leash = mirror ?: return
        try {
            val transaction = SurfaceControl.Transaction()
            // Transaction.remove() is absent on some Android 15 vendor builds.
            // Detach the mirror from its parent, apply, then release our handle.
            invokeTransaction(transaction, "reparent", leash, null)
            invokeTransaction(transaction, "apply")
            invokeRelease(leash)
            log("MIRROR", "Leash mirror dilepas dengan reparent(null)")
        } catch (t: Throwable) {
            log("MIRROR_RELEASE_ERROR", android.util.Log.getStackTraceString(t.cause ?: t))
            runCatching { invokeRelease(leash) }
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
        vararg args: Any?
    ) {
        val method = transaction.javaClass.methods.firstOrNull { candidate ->
            candidate.name == methodName && candidate.parameterTypes.size == args.size &&
                candidate.parameterTypes.indices.all { index ->
                    val arg = args[index]
                    val type = candidate.parameterTypes[index]
                    if (arg == null) !type.isPrimitive
                    else type.isAssignableFrom(arg.javaClass) ||
                        (type.isPrimitive && arg is Number)
                }
        } ?: transaction.javaClass.declaredMethods.firstOrNull { candidate ->
            candidate.name == methodName && candidate.parameterTypes.size == args.size
        } ?: error("SurfaceControl.Transaction.$methodName tidak tersedia")
        method.isAccessible = true
        method.invoke(transaction, *args)
    }
}
