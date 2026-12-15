package com.kerenpandi.displayvirtual

import android.accessibilityservice.AccessibilityService
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

/**
 * A full-screen, non-touchable accessibility overlay.
 *
 * The overlay surface spans the complete phone display, while its canvas paints
 * only the floating Overlay Display window. This keeps the mini window hidden
 * without covering the launcher, keyboard, status bar, or other app windows.
 * FLAG_NOT_TOUCHABLE guarantees that gestures continue to reach the underlying UI.
 */
class DisplayAccessibilityService : AccessibilityService() {
    private var windowManager: WindowManager? = null
    private var mask: FullScreenMaskView? = null
    private var lastBounds: Rect? = null
    private var lastReport = ""
    private val handler = Handler(Looper.getMainLooper())
    private var pendingMaskRemoval: Runnable? = null
    private var hostView: View? = null

    companion object {
        @Volatile var instance: DisplayAccessibilityService? = null
            private set
    }

    /** Menampilkan UI aplikasi di atas jendela "Overlay #1" (touchable, layout tetap). */
    fun showHost(view: View): Boolean {
        val wm = windowManager ?: return false
        removeMask()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            if (Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0
                setFitInsetsIgnoringVisibility(true)
            }
        }
        return try {
            if (view.parent == null) wm.addView(view, params) else wm.updateViewLayout(view, params)
            hostView = view
            log("ACCESSIBILITY_HOST", "UI aplikasi di-host di accessibility overlay; Overlay #1 tertutup.")
            true
        } catch (t: Throwable) {
            log("ACCESSIBILITY_HOST_ERROR", android.util.Log.getStackTraceString(t))
            false
        }
    }

    fun removeHost(view: View) {
        if (hostView !== view) return
        runCatching { windowManager?.removeViewImmediate(view) }
        hostView = null
        log("ACCESSIBILITY_HOST", "UI aplikasi dilepas dari accessibility overlay.")
        scanOverlayWindow()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        instance = this
        log("ACCESSIBILITY", "Service terhubung; full-screen non-touchable overlay siap.")
        scanOverlayWindow()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            scanOverlayWindow()
        }
    }

    private fun scanOverlayWindow() {
        if (Build.VERSION.SDK_INT < 21) return
        if (hostView != null) { if (mask != null) removeMask(); return }
        var match: Rect? = null
        val summaries = ArrayList<String>()
        for (window in windows.orEmpty()) {
            val title = window.title?.toString().orEmpty()
            val bounds = Rect().also { window.getBoundsInScreen(it) }
            summaries += "title='$title' type=${window.type} display=${if (Build.VERSION.SDK_INT >= 30) window.displayId else 0} bounds=$bounds"
            val rootNode = runCatching { window.root }.getOrNull()
            val nodeMatches = runCatching {
                rootNode?.findAccessibilityNodeInfosByText("Overlay")?.isNotEmpty() == true
            }.getOrDefault(false)
            rootNode?.recycle()

            val titleMatches = title.contains("Overlay", true) ||
                title.contains("Overlay Display", true) || nodeMatches
            val screen = resources.displayMetrics
            val onPrimaryDisplay = Build.VERSION.SDK_INT < 30 || window.displayId == 0
            val aspect = if (bounds.height() > 0) bounds.width().toFloat() / bounds.height() else 0f
            val isUntitledMiniSystemWindow = title.isBlank() &&
                window.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                bounds.width() >= screen.widthPixels * 0.22f &&
                bounds.width() <= screen.widthPixels * 0.85f &&
                bounds.height() >= screen.heightPixels * 0.12f &&
                bounds.height() <= screen.heightPixels * 0.75f &&
                aspect in 0.55f..1.8f
            val looksLikeMiniWindow = bounds.width() > 0 && bounds.height() > 0 &&
                bounds.width() < screen.widthPixels * 0.95f &&
                bounds.height() < screen.heightPixels * 0.95f
            val overlayCandidate = (titleMatches && looksLikeMiniWindow) || isUntitledMiniSystemWindow

            if (overlayCandidate && onPrimaryDisplay) {
                val dockPrefs = getSharedPreferences("display_ui", MODE_PRIVATE)
                val dock = Rect(
                    dockPrefs.getInt("dock_left", 0),
                    dockPrefs.getInt("dock_top", 0),
                    dockPrefs.getInt("dock_right", 0),
                    dockPrefs.getInt("dock_bottom", 0)
                )
                val intersection = Rect(dock)
                intersection.intersect(bounds)
                val overlap = if (bounds.width() > 0 && bounds.height() > 0) {
                    intersection.width().toFloat() * intersection.height() /
                        (bounds.width().toFloat() * bounds.height())
                } else 0f
                val fitsDock = dock.width() > 0 && dock.height() > 0 && overlap >= 0.12f
                if (fitsDock) {
                    log("ACCESSIBILITY_DOCK", "Mini overlay berada di area dock; dibiarkan terlihat. bounds=$bounds dock=$dock")
                    removeMask()
                    return
                }
                match = Rect(bounds)
                log("ACCESSIBILITY_TARGET", "Target mini overlay ditemukan; full-screen mask hanya menggambar area=$bounds")
                break
            }
        }

        val summary = summaries.joinToString(" | ").take(3500)
        if (summary != lastReport) {
            log("ACCESS_WINDOWS", summary.ifBlank { "Tidak ada jendela yang dapat diakses." })
            lastReport = summary
        }

        if (match == null) {
            if (mask != null && pendingMaskRemoval == null) {
                val removal = Runnable {
                    pendingMaskRemoval = null
                    if (lastBounds != null) {
                        removeMask()
                        log("ACCESSIBILITY_MASK", "Target overlay tidak muncul kembali setelah jeda transisi; mask dilepas.")
                    }
                }
                pendingMaskRemoval = removal
                handler.postDelayed(removal, 1800L)
                log("ACCESSIBILITY_MASK", "Target sementara tidak terdeteksi; mask dipertahankan 1800ms.")
            }
            return
        }
        pendingMaskRemoval?.let(handler::removeCallbacks)
        pendingMaskRemoval = null
        showMask(match!!)
    }

    private fun showMask(bounds: Rect) {
        val wm = windowManager ?: return
        val screen = Rect(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val clipped = Rect(bounds)
        if (!clipped.intersect(screen)) {
            log("ACCESSIBILITY_MASK", "Target berada di luar area layar; mask tidak diperbarui. bounds=$bounds")
            return
        }
        val view = mask ?: FullScreenMaskView(this).also { mask = it }
        view.setMaskBounds(clipped)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            if (Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0
                setFitInsetsIgnoringVisibility(true)
            }
        }

        try {
            if (view.parent == null) {
                wm.addView(view, params)
                log("ACCESSIBILITY_MASK", "Full-screen accessibility overlay terpasang; screen=${screen.width()}x${screen.height()}, target=$clipped, touch=pass-through.")
            } else {
                wm.updateViewLayout(view, params)
            }
            lastBounds = Rect(clipped)
            view.invalidate()
        } catch (t: Throwable) {
            log("ACCESSIBILITY_MASK_ERROR", android.util.Log.getStackTraceString(t))
        }
    }

    private fun removeMask() {
        pendingMaskRemoval?.let(handler::removeCallbacks)
        pendingMaskRemoval = null
        val view = mask ?: return
        runCatching { windowManager?.removeViewImmediate(view) }
        mask = null
        lastBounds = null
        log("ACCESSIBILITY_MASK", "Full-screen accessibility overlay dilepas.")
    }

    private fun log(tag: String, message: String) {
        val line = "[${System.currentTimeMillis()}] $tag: $message"
        android.util.Log.i("DisplayVirtual", line)
        val prefs = getSharedPreferences("diagnostics", MODE_PRIVATE)
        val old = prefs.getString("service_log", "").orEmpty()
        prefs.edit().putString("service_log", (old + line + "\n").takeLast(18000)).apply()
    }

    override fun onInterrupt() {
        log("ACCESSIBILITY", "Service interrupted.")
        removeMask()
    }

    override fun onDestroy() {
        instance = null
        hostView?.let { runCatching { windowManager?.removeViewImmediate(it) } }
        hostView = null
        removeMask()
        super.onDestroy()
    }

    private class FullScreenMaskView(context: android.content.Context) : View(context) {
        private val paint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
            isAntiAlias = false
        }
        private val maskBounds = Rect()

        init {
            setBackgroundColor(Color.TRANSPARENT)
            setWillNotDraw(false)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
        }

        fun setMaskBounds(bounds: Rect) {
            if (maskBounds != bounds) {
                maskBounds.set(bounds)
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!maskBounds.isEmpty) canvas.drawRect(maskBounds, paint)
        }
    }
}
