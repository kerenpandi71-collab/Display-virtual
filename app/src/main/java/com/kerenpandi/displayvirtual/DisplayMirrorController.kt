package com.kerenpandi.displayvirtual

import android.view.SurfaceControl
import android.view.SurfaceView

/** Best-effort display mirror. Android may block hidden SurfaceControl APIs on some ROMs. */
class DisplayMirrorController(private val log: (String, String) -> Unit) {
    private var mirror: SurfaceControl? = null

    fun attach(displayId: Int, target: SurfaceView): Boolean {
        release()
        return try {
            val method = SurfaceControl::class.java.getDeclaredMethod("mirrorDisplay", Int::class.javaPrimitiveType)
            method.isAccessible = true
            val leash = method.invoke(null, displayId) as SurfaceControl
            SurfaceControl.Transaction().reparent(leash, target.surfaceControl).show(leash).apply()
            mirror = leash
            log("MIRROR", "SurfaceControl mirror attached to displayId=$displayId")
            true
        } catch (t: Throwable) {
            log("MIRROR_ERROR", android.util.Log.getStackTraceString(t))
            false
        }
    }

    fun release() {
        runCatching {
            mirror?.let { SurfaceControl.Transaction().reparent(it, null).remove(it).apply() }
        }.onFailure { log("MIRROR_RELEASE_ERROR", it.message ?: it.javaClass.simpleName) }
        mirror = null
    }
}
