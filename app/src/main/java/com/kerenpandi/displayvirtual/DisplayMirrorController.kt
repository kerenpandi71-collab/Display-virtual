package com.kerenpandi.displayvirtual

import android.view.SurfaceControl
import android.view.SurfaceView

/**
 * Best-effort SurfaceControl mirror.
 * Hidden platform APIs may be blocked by Android/ROM policy; failures are logged.
 */
class DisplayMirrorController(private val log: (String, String) -> Unit) {
    private var mirror: SurfaceControl? = null

    fun attach(displayId: Int, target: SurfaceView): Boolean {
        release()
        return try {
            val mirrorMethod = SurfaceControl::class.java.getDeclaredMethod(
                "mirrorDisplay", Int::class.javaPrimitiveType
            ).apply { isAccessible = true }
            val leash = mirrorMethod.invoke(null, displayId) as SurfaceControl
            val transaction = SurfaceControl.Transaction()
            invokeTransaction(transaction, "reparent", leash, target.surfaceControl)
            invokeTransaction(transaction, "show", leash)
            invokeTransaction(transaction, "apply")
            mirror = leash
            log("MIRROR", "Mirror SurfaceControl terpasang; displayId=$displayId")
            true
        } catch (t: Throwable) {
            log("MIRROR_ERROR", android.util.Log.getStackTraceString(t))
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
            log("MIRROR", "Leash mirror dilepas")
        } catch (t: Throwable) {
            log("MIRROR_RELEASE_ERROR", android.util.Log.getStackTraceString(t))
        } finally {
            mirror = null
        }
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
