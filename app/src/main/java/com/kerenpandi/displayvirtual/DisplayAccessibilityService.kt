package com.kerenpandi.displayvirtual

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Covers only the small Android Overlay Display preview window.
 * The cover is NOT_TOUCHABLE so it does not intercept app or trackpad input.
 */
class DisplayAccessibilityService : AccessibilityService() {
    private var windowManager: WindowManager? = null
    private var mask: View? = null
    private var lastBounds: Rect? = null
    private var lastReport = ""
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingMaskRemoval: Runnable? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        log("ACCESSIBILITY", "Service terhubung; mulai mencari jendela Overlay Display.")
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
        var match: Rect? = null
        val summaries = ArrayList<String>()
        for (window in windows.orEmpty()) {
            val title = window.title?.toString().orEmpty()
            val bounds = Rect().also { window.getBoundsInScreen(it) }
            summaries += "title='$title' type=${window.type} display=${if (Build.VERSION.SDK_INT >= 30) window.displayId else 0} bounds=$bounds"
            val rootNode = runCatching { window.root }.getOrNull()
            val nodeMatches = runCatching { rootNode?.findAccessibilityNodeInfosByText("Overlay")?.isNotEmpty() == true }.getOrDefault(false)
            rootNode?.recycle()
            val titleMatches = title.contains("Overlay", ignoreCase = true) ||
                title.contains("Overlay Display", ignoreCase = true) || nodeMatches
            val screen = resources.displayMetrics
            val onPrimaryDisplay = Build.VERSION.SDK_INT < 30 || window.displayId == 0
            // Android 15 / vendor ROMs often expose the floating Overlay Display window
            // as an untitled TYPE_SYSTEM window, so title matching alone misses it.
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
            val overlayCandidate = titleMatches && looksLikeMiniWindow || isUntitledMiniSystemWindow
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
                val overlap = if (bounds.width() > 0 && bounds.height() > 0)
                    intersection.width().toFloat() * intersection.height() / (bounds.width().toFloat() * bounds.height())
                else 0f
                val fitsDock = dock.width() > 0 && dock.height() > 0 && overlap >= 0.12f
                if (fitsDock) {
                    log("ACCESSIBILITY_DOCK", "Mini overlay berada di area dock; jendela dibiarkan terlihat. bounds=$bounds dock=$dock")
                    removeMask()
                    return
                }
                match = Rect(bounds)
                log("ACCESSIBILITY_TARGET", "Mini overlay terdeteksi; title='$title' type=${window.type} bounds=$bounds; menutup selain area dock.")
                break
            }
        }
        val summary = summaries.joinToString(" | ").take(3500)
        if (summary != lastReport) {
            log("ACCESS_WINDOWS", summary.ifBlank { "Tidak ada jendela yang dapat diakses." })
            lastReport = summary
        }
        if (match == null) {
            // Window enumeration briefly drops the floating display during app/task
            // transitions on this ROM. Keep the last cover briefly to avoid flashing.
            if (mask != null && pendingMaskRemoval == null) {
                val removal = Runnable {
                    pendingMaskRemoval = null
                    if (lastBounds != null) {
                        removeMask()
                        log("ACCESSIBILITY_MASK", "Overlay tidak muncul kembali setelah jeda transisi; mask dilepas.")
                    }
                }
                pendingMaskRemoval = removal
                handler.postDelayed(removal, 1800L)
                log("ACCESSIBILITY_MASK", "Jendela overlay sementara tidak terdeteksi; mask dipertahankan 1800ms.")
            }
            return
        }
        pendingMaskRemoval?.let { handler.removeCallbacks(it) }
        pendingMaskRemoval = null
        showMask(match!!)
    }

    private fun showMask(bounds: Rect) {
        val wm = windowManager ?: return
        if (lastBounds == bounds && mask != null) return
        val view = mask ?: View(this).apply {
            setBackgroundColor(Color.BLACK)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }.also { mask = it }
        val params = WindowManager.LayoutParams(
            bounds.width().coerceAtLeast(1),
            bounds.height().coerceAtLeast(1),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = bounds.left
            y = bounds.top
        }
        try {
            if (view.parent == null) wm.addView(view, params) else wm.updateViewLayout(view, params)
            lastBounds = Rect(bounds)
            log("ACCESSIBILITY_MASK", "Mini overlay ditutup secara visual; bounds=$bounds; sentuhan diteruskan.")
        } catch (t: Throwable) {
            log("ACCESSIBILITY_MASK_ERROR", android.util.Log.getStackTraceString(t))
        }
    }

    private fun removeMask() {
        pendingMaskRemoval?.let { handler.removeCallbacks(it) }
        pendingMaskRemoval = null
        val view = mask ?: return
        runCatching { windowManager?.removeView(view) }
        mask = null
        lastBounds = null
        log("ACCESSIBILITY_MASK", "Jendela overlay tidak terdeteksi; penutup dilepas.")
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
        removeMask()
        super.onDestroy()
    }
}
