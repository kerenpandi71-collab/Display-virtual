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

            // Fill the preview width. Portrait uses a centered vertical crop
            // rather than shrinking the image and leaving side gutters.
            val widthScale = target.width.toFloat() / sourceWidth.toFloat()
            val heightScale = target.height.toFloat() / sourceHeight.toFloat()
            val scale = if (fillWidth) maxOf(widthScale, heightScale) else minOf(widthScale, heightScale)
            val fittedWidth = sourceWidth * scale
            val fittedHeight = sourceHeight * scale
            val left = (target.width - fittedWidth) / 2f
            val top = (target.height - fittedHeight) / 2f

            val transaction = SurfaceControl.Transaction()
            invokeTransaction(transaction, "reparent", leash, target.surfaceControl)
            invokeTransaction(transaction, "setMatrix", leash, scale, 0f, 0f, scale)
            invokeTransaction(transaction, "setPosition", leash, left, top)
            invokeTransaction(transaction, "show", leash)
            invokeTransaction(transaction, "apply")
            mirror = leash
            log(
                "MIRROR",
                "Mirror terpasang utuh; displayId=$displayId source=${sourceWidth}x$sourceHeight target=${target.width}x${target.height} scale=$scale offset=${left},$top"
            )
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
