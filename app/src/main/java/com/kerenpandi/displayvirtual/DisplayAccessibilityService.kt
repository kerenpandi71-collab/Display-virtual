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
    private var hostParams: WindowManager.LayoutParams? = null
    private val pendingLog = StringBuilder()
    private val flushLog = Runnable { persistLog() }

    companion object {
        @Volatile var instance: DisplayAccessibilityService? = null
            private set
    }

    /** Menampilkan UI aplikasi di atas jendela "Overlay #1" (touchable, layout tetap). */
    /** Lock the host overlay orientation (used by the fullscreen landscape/portrait modes). */
    fun setHostOrientation(orientation: Int) {
        val view = hostView ?: return
        val params = hostParams ?: return
        if (params.screenOrientation == orientation) return
        params.screenOrientation = orientation
        runCatching { windowManager?.updateViewLayout(view, params) }
            .onFailure { log("ACCESSIBILITY_HOST_ERROR", android.util.Log.getStackTraceString(it)) }
    }

    /** Keep (true) or cover (false) the phone's own status bar above the hosted UI. */
    fun setHostStatusBar(keep: Boolean) {
        val view = hostView ?: return
        val params = hostParams ?: return
        applyStatusBarMode(params, keep)
        runCatching { windowManager?.updateViewLayout(view, params) }
            .onFailure { log("ACCESSIBILITY_HOST_ERROR", android.util.Log.getStackTraceString(it)) }
    }

    private fun applyStatusBarMode(params: WindowManager.LayoutParams, keep: Boolean) {
        hostKeepStatusBar = keep
        applyHostFlags(params)
        if (keep && Build.VERSION.SDK_INT >= 30) {
            // The window frame stops below the phone's status bar: clock, battery and
            // notification icons stay visible and the status bar stays touchable.
            // While host input is enabled the frame also stops above the IME, so the
            // Android keyboard stays visible instead of hidden behind this overlay.
            params.fitInsetsTypes = android.view.WindowInsets.Type.statusBars() or
                if (hostInputEnabled) android.view.WindowInsets.Type.ime() else 0
            params.setFitInsetsIgnoringVisibility(true)
            params.y = 0
            params.height = WindowManager.LayoutParams.MATCH_PARENT
        } else if (keep) {
            val id = resources.getIdentifier("status_bar_height", "dimen", "android")
            val top = if (id > 0) resources.getDimensionPixelSize(id) else 0
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            params.y = top
            params.height = resources.displayMetrics.heightPixels - top
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            params.y = 0
            params.height = WindowManager.LayoutParams.MATCH_PARENT
            if (Build.VERSION.SDK_INT >= 30) {
                params.fitInsetsTypes = if (hostInputEnabled) android.view.WindowInsets.Type.ime() else 0
                params.setFitInsetsIgnoringVisibility(true)
            }
        }
    }

    @Volatile private var hostInputEnabled = false
    @Volatile private var hostKeepStatusBar = true

    /**
     * Temporarily make the host window focusable and shrink it above the IME so the
     * phone's Android keyboard can be used (typing panel, text fields in sheets).
     * Accessibility overlays sit above the IME layer, so without the IME inset fit
     * the keyboard would open behind our opaque window and stay invisible.
     */
    fun setHostInput(enable: Boolean) {
        hostInputEnabled = enable
        val view = hostView ?: return
        val params = hostParams ?: return
        applyStatusBarMode(params, hostKeepStatusBar)
        runCatching { windowManager?.updateViewLayout(view, params) }
            .onFailure { log("ACCESSIBILITY_HOST_ERROR", android.util.Log.getStackTraceString(it)) }
    }

    private fun applyHostFlags(params: WindowManager.LayoutParams) {
        val base = WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        params.flags = if (hostInputEnabled) base
            else base or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
    }

    fun showHost(
        view: View,
        orientation: Int = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
        keepStatusBar: Boolean = true
    ): Boolean {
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
            screenOrientation = orientation
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            if (Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0
                setFitInsetsIgnoringVisibility(true)
            }
            // Ask the phone panel for its highest refresh rate (90/120 Hz) while the
            // desktop is shown, so cursor + mirrored frames are presented smoothly.
            if (Build.VERSION.SDK_INT >= 23) runCatching {
                @Suppress("DEPRECATION")
                val display = wm.defaultDisplay
                val current = display.mode
                val best = display.supportedModes
                    .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
                    .maxByOrNull { it.refreshRate }
                if (best != null) {
                    preferredDisplayModeId = best.modeId
                    preferredRefreshRate = best.refreshRate
                }
            }
        }
        applyStatusBarMode(params, keepStatusBar)
        return try {
            if (view.parent == null) wm.addView(view, params) else wm.updateViewLayout(view, params)
            hostView = view
            hostParams = params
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
        hostParams = null
        log("ACCESSIBILITY_HOST", "UI aplikasi dilepas dari accessibility overlay.")
        scanOverlayWindow()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        instance = this
        log("ACCESSIBILITY", "Service terhubung; full-screen non-touchable overlay siap.")
        // After a crash / soft reboot no session is running: remove the leftover overlay display
        // so Android doesn't recreate it on every boot (that caused repeated SystemUI crashes).
        if (!SafetyCleanup.sessionActive) SafetyCleanup.resetOverlay(this)?.let { log("SAFETY", it) }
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

    /** Logging is buffered in memory and persisted at most every 1.5 s (no disk I/O per event). */
    private fun log(tag: String, message: String) {
        val line = "[${System.currentTimeMillis()}] $tag: $message"
        android.util.Log.i("DisplayVirtual", line)
        synchronized(pendingLog) { pendingLog.append(line).append('\n') }
        handler.removeCallbacks(flushLog)
        handler.postDelayed(flushLog, 1500L)
    }

    private fun persistLog() {
        val chunk = synchronized(pendingLog) { pendingLog.toString().also { pendingLog.setLength(0) } }
        if (chunk.isEmpty()) return
        val prefs = getSharedPreferences("diagnostics", MODE_PRIVATE)
        val old = prefs.getString("service_log", "").orEmpty()
        prefs.edit().putString("service_log", (old + chunk).takeLast(18000)).apply()
    }

    override fun onInterrupt() {
        log("ACCESSIBILITY", "Service interrupted.")
        removeMask()
    }

    override fun onDestroy() {
        handler.removeCallbacks(flushLog)
        persistLog()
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

/** Crash-loop protection: clears a leftover overlay display without needing Shizuku. */
object SafetyCleanup {
    @Volatile var sessionActive = false

    /** Returns a log message when something was reset, null otherwise. */
    fun resetOverlay(context: android.content.Context): String? {
        val resolver = context.contentResolver
        val current = runCatching { android.provider.Settings.Global.getString(resolver, "overlay_display_devices") }.getOrNull()
        if (current.isNullOrBlank() || current == "null") return null
        val granted = context.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) return "Overlay display tertinggal ($current) tetapi WRITE_SECURE_SETTINGS belum diberikan."
        return runCatching {
            android.provider.Settings.Global.putString(resolver, "overlay_display_devices", null)
            "Overlay display tertinggal ($current) dihapus otomatis setelah crash/reboot."
        }.getOrElse { "Gagal menghapus overlay tertinggal: ${it.message}" }
    }
}

class BootCleanupReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
        SafetyCleanup.sessionActive = false
        SafetyCleanup.resetOverlay(context)?.let { android.util.Log.i("DisplayVirtual", it) }
    }
}
