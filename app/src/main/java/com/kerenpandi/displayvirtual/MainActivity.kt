package com.kerenpandi.displayvirtual

import android.app.Activity
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.IBinder
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.*
import rikka.shizuku.Shizuku

class MainActivity : Activity() {
    private val requestCode = 710
    private val inputBridge = InputBridge({ mirrorUserService?.takeIf { it.isBinderAlive } }, ::addLog)
    private val virtualMouse = VirtualMouse(inputBridge)
    private var displayId = -1
        set(value) { field = value; inputBridge.displayId = value }
    private var pendingMirrorDisplayId = -1
    private var downX = 0f
    private var downY = 0f
    private var padStartX = 0f
    private var padStartY = 0f
    private var touchDownTime = 0L
    private val touchInputExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var previewDownX = 0f
    private var previewDownY = 0f
    private var mirrorSourceWidth = 720
    private var mirrorSourceHeight = 900
    private var pointerX = 0f
    private var pointerY = 0f
    private var pointerVisible = false
    private lateinit var pointerOverlay: View
    private val diagnosticLog = StringBuilder()
    private lateinit var status: TextView
    private lateinit var preview: TextView
    private lateinit var mirrorView: SurfaceView
    private lateinit var mirrorController: DisplayMirrorController
    private lateinit var root: FrameLayout
    private lateinit var settingsButton: View
    private var uiHosted = false
    private lateinit var header: LinearLayout
    private lateinit var column: LinearLayout
    private lateinit var previewFrame: FrameLayout
    private lateinit var desktopControlRow: View
    private lateinit var desktopKeyboard: View
    private var menuPreviewHeightPx = 0
    private var previewHome: ViewGroup? = null
    private var previewHomeIndex = 0
    private var previewHomeParams: ViewGroup.LayoutParams? = null
    private lateinit var fullscreenBar: LinearLayout
    private lateinit var fullscreenToggle: TextView
    private lateinit var homeMenu: LinearLayout
    private lateinit var shizukuDot: View
    private lateinit var overlayDot: View
    private lateinit var accessDot: View
    private lateinit var resChip: TextView
    private var assistantSheet: View? = null
    private var overlaySheet: View? = null
    private var overlaySheetHasInput = false
    private lateinit var deckController: LaptopDeck
    private var inputMode: String
        get() = uiPrefs.getString("input_mode", "touch") ?: "touch"
        set(value) { uiPrefs.edit().putString("input_mode", value).apply() }
    private val customWidth get() = uiPrefs.getInt("custom_width", 720)
    private val customHeight get() = uiPrefs.getInt("custom_height", 900)
    private val customDpi get() = uiPrefs.getInt("custom_dpi", 200)
    /** 0 = deck, 1 = fullscreen portrait, 2 = fullscreen landscape */
    private var fullscreenMode = 0
    private var fullscreenBusy = false
    private val uiPrefs by lazy { getSharedPreferences("display_options", MODE_PRIVATE) }
    private var keepStatusBar: Boolean
        get() = uiPrefs.getBoolean("keep_status_bar", true)
        set(value) { uiPrefs.edit().putBoolean("keep_status_bar", value).apply() }
    private var navBarInsetBottom = -1
    private var portraitDeck = true
    private val deckOrientation get() =
        if (portraitDeck) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hideFullscreenBar = Runnable { if (::fullscreenBar.isInitialized) fullscreenBar.visibility = View.GONE }
    private val dm by lazy { getSystemService(DISPLAY_SERVICE) as DisplayManager }
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { runOnUiThread { addLog("SHIZUKU", "Binder tersambung"); refreshStatus() } }
    private val binderDeadListener = Shizuku.OnBinderDeadListener { runOnUiThread { mirrorUserService = null; addLog("SHIZUKU", "Binder terputus"); refreshStatus() } }
    private var mirrorUserService: IBinder? = null
    private val mirrorServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, DisplayMirrorUserService::class.java))
            .processNameSuffix("display-mirror")
            .tag("display-virtual-wms-mirror")
            .version(4)
            .daemon(false)
    }
    private val mirrorServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            mirrorUserService = service
            val readFramebuffer = runCatching {
                Shizuku.checkRemotePermission("android.permission.READ_FRAME_BUFFER") == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            addLog("MIRROR_SERVICE", "UserService tersambung; READ_FRAME_BUFFER=$readFramebuffer")
            runOnUiThread {
                if (pendingMirrorDisplayId >= 0) attachPendingMirror(pendingMirrorDisplayId)
                refreshStatus()
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            mirrorUserService = null
            addLog("MIRROR_SERVICE", "UserService terputus")
            runOnUiThread { refreshStatus() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = LaptopDeck.BG
        window.navigationBarColor = LaptopDeck.BG
        portraitDeck = resources.configuration.orientation != android.content.res.Configuration.ORIENTATION_LANDSCAPE
        // Dock lama sudah dihapus; kosongkan agar mask tidak salah membaca area dock.
        getSharedPreferences("display_ui", MODE_PRIVATE).edit().clear().apply()
        buildUi()
        mirrorController = DisplayMirrorController(::addLog)
        mirrorView.holder.addCallback(object : android.view.SurfaceHolder.Callback {
            override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                val id = pendingMirrorDisplayId
                if (id >= 0) attachPendingMirror(id)
            }
            override fun surfaceChanged(holder: android.view.SurfaceHolder, format: Int, width: Int, height: Int) {
                val id = pendingMirrorDisplayId
                if (id < 0) return
                // Resized/rotated preview: re-fit the existing mirror instead of rebuilding it.
                if (mirrorController.isAttached()) {
                    mirrorController.relayout(mirrorView, mirrorSourceWidth, mirrorSourceHeight, cropPreview())
                    if (pointerVisible) showMouseCursor()
                } else attachPendingMirror(id)
            }
            override fun surfaceDestroyed(holder: android.view.SurfaceHolder) { mirrorController.release() }
        })
        addLog("APP", "Aplikasi dimulai; SDK=" + android.os.Build.VERSION.SDK_INT)
        if (!SafetyCleanup.sessionActive) SafetyCleanup.resetOverlay(this)?.let { addLog("SAFETY", it) }
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        refreshStatus()
        Shizuku.addRequestPermissionResultListener { code, result ->
            if (code == requestCode) { addLog("SHIZUKU", "Hasil permintaan izin=$result"); refreshStatus(); toast(if (result == PackageManager.PERMISSION_GRANTED) "Shizuku diizinkan" else "Izin Shizuku ditolak") }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        if (displayId >= 0) hostUiInOverlay()
    }

    /**
     * Pindahkan seluruh UI (preview + touchpad + keyboard) ke window accessibility overlay.
     * Window ini berada di atas jendela sistem "Overlay #1", sehingga jendela mini itu tertutup
     * oleh UI kita sendiri. Layout tetap sama: desktop TIDAK menjadi fullscreen.
     */
    private fun hostUiInOverlay(): Boolean {
        if (uiHosted) return true
        val service = DisplayAccessibilityService.instance
        if (service == null) {
            addLog("HOST", "Accessibility service belum aktif; UI tetap di activity")
            return false
        }
        setContentView(View(this).apply { setBackgroundColor(Color.rgb(15, 20, 30)) })
        // Settings is available only in the pre-start control screen, never over the desktop keyboard.
        settingsButton.visibility = View.GONE
        header.visibility = View.GONE
        status.visibility = View.GONE
        homeMenu.visibility = View.GONE
        applyRootPadding()
        val ok = service.showHost(root, if (fullscreenMode == 2) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else if (fullscreenMode == 1) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else deckOrientation,
            keepStatusBar)
        if (!ok) {
            settingsButton.visibility = View.VISIBLE
            header.visibility = View.VISIBLE
            homeMenu.visibility = View.VISIBLE
            root.setPadding(0, 0, 0, 0)
            setContentView(root)
            addLog("HOST_ERROR", "Gagal memindahkan UI ke accessibility overlay")
            return false
        }
        uiHosted = true
        if (portraitDeck) {
            // Reveal the desktop workspace only after Start succeeds.
            previewFrame.visibility = View.VISIBLE
            desktopControlRow.visibility = View.VISIBLE
            desktopKeyboard.visibility = View.VISIBLE
            previewFrame.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            (desktopControlRow.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = 0
            column.setPadding(0, dp(4), 0, 0)
            column.requestLayout()
        }
        applyRootPadding()
        addLog("HOST", "UI aktif dipindah ke accessibility overlay; layout desktop diperluas; statusBar=$keepStatusBar")
        return true
    }

    private fun returnUiToActivity() {
        closeOverlaySheet()
        if (!uiHosted) return
        DisplayAccessibilityService.instance?.removeHost(root)
        (root.parent as? android.view.ViewGroup)?.removeView(root)
        root.setPadding(0, 0, 0, 0)
        uiHosted = false
        if (portraitDeck) {
            // Stop returns to the minimal three-action menu.
            previewFrame.visibility = View.GONE
            desktopControlRow.visibility = View.GONE
            desktopKeyboard.visibility = View.GONE
            previewFrame.layoutParams = LinearLayout.LayoutParams(-1, menuPreviewHeightPx)
            (desktopControlRow.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = dp(4)
            column.setPadding(0, dp(4), 0, dp(6))
            column.requestLayout()
        }
        settingsButton.visibility = View.VISIBLE
        header.visibility = View.VISIBLE
        homeMenu.visibility = View.VISIBLE
        if (!portraitDeck) status.visibility = View.VISIBLE
        if (!isFinishing && !isDestroyed) setContentView(root)
        addLog("HOST", "UI dikembalikan ke activity")
    }

    private fun isGestureNav() = runCatching {
        Settings.Secure.getInt(contentResolver, "navigation_mode", 0) == 2
    }.getOrDefault(false)

    private fun applyRootPadding() {
        // When the phone status bar is kept, the overlay window already starts below it.
        val top = if (uiHosted && keepStatusBar || fullscreenMode != 0) 0 else systemBarHeight("status_bar_height")
        val dimen = systemBarHeight("navigation_bar_height")
        val bottom = when {
            fullscreenMode != 0 -> 0
            // Hosted desktop with gesture navigation: no reserved strip, the keyboard deck
            // reaches the bottom and the gesture pill overlaps its edge slightly.
            // 3-button navigation keeps the real inset so controls stay above the buttons.
            uiHosted && isGestureNav() -> 0
            uiHosted && navBarInsetBottom >= 0 -> navBarInsetBottom
            navBarInsetBottom in 1 until dimen -> navBarInsetBottom
            else -> dimen
        }
        root.setPadding(0, top, 0, bottom)
    }

    private fun systemBarHeight(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    override fun onDestroy() {
        if (uiHosted) { DisplayAccessibilityService.instance?.removeHost(root); uiHosted = false }
        mirrorController.release()
        if (mirrorUserService != null && ShizukuShell.available()) {
            runCatching { Shizuku.unbindUserService(mirrorServiceArgs, mirrorServiceConnection, true) }
            mirrorUserService = null
        }
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        super.onDestroy()
    }

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(LaptopDeck.BG) }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bottom = if (android.os.Build.VERSION.SDK_INT >= 30)
                insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom else 0
            if (bottom > 0 && bottom != navBarInsetBottom) {
                navBarInsetBottom = bottom
                applyRootPadding()
            }
            insets
        }
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val portraitLayout = portraitDeck
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (portraitLayout) setPadding(0, dp(4), 0, dp(6))
            else setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
        settingsButton = TextView(this).apply {
            text = "⚙"; textSize = 20f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(LaptopDeck.PANEL, 12, LaptopDeck.STROKE)
            contentDescription = "Pengaturan"
            setOnClickListener { showSettings() }
        }
        header.addView(action("MULAI DISPLAY", primary = true) { startDisplay() },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) })
        header.addView(action("STOP") { stopDisplay() },
            LinearLayout.LayoutParams(dp(84), dp(44)).apply { marginEnd = dp(6) })
        header.addView(settingsButton, LinearLayout.LayoutParams(dp(44), dp(44)))
        column.addView(header)
        status = TextView(this).apply {
            textSize = 11f; setTextColor(LaptopDeck.TEXT_DIM)
            setPadding(dp(2), 0, 0, dp(6))
        }
        column.addView(status)
        if (portraitLayout) status.visibility = View.GONE
        homeMenu = buildHomeMenu()
        column.addView(homeMenu, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        previewFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(5, 8, 14))
            background = rounded(Color.rgb(5, 8, 14), 22, LaptopDeck.STROKE)
            clipToOutline = true
        }
        mirrorView = SurfaceView(this)
        preview = TextView(this).apply {
            text = ""
            gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER
            textSize = 15f; setTextColor(Color.LTGRAY)
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
        }
        previewFrame.addView(mirrorView, FrameLayout.LayoutParams(-1, -1))
        previewFrame.addView(preview, FrameLayout.LayoutParams(-1, -1))
        // Small cursor view moved with translationX/Y: a GPU property change per frame,
        // no full-screen redraw, so the pointer stays smooth even at 120 Hz.
        pointerOverlay = object : View(this) {
            private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat()
                strokeJoin = Paint.Join.ROUND
            }
            private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; style = Paint.Style.FILL
            }
            private val arrow = android.graphics.Path().apply {
                moveTo(0f, 0f)
                lineTo(0f, dp(25).toFloat())
                lineTo(dp(6).toFloat(), dp(19).toFloat())
                lineTo(dp(11).toFloat(), dp(30).toFloat())
                lineTo(dp(16).toFloat(), dp(27).toFloat())
                lineTo(dp(11).toFloat(), dp(16).toFloat())
                lineTo(dp(20).toFloat(), dp(16).toFloat())
                close()
            }
            override fun onDraw(canvas: Canvas) {
                canvas.save()
                canvas.translate(dp(1).toFloat(), dp(1).toFloat())
                canvas.scale(0.85f, 0.85f)
                canvas.drawPath(arrow, outline)
                canvas.drawPath(arrow, fill)
                canvas.restore()
            }
        }.apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
        }
        previewFrame.addView(pointerOverlay, FrameLayout.LayoutParams(dp(22), dp(30)))
        mirrorView.setOnTouchListener { view, event -> view.parent?.requestDisallowInterceptTouchEvent(true); handlePreviewTouch(event) }

        val screenH = resources.displayMetrics.heightPixels
        val screenW = resources.displayMetrics.widthPixels
        val previewHeight = if (portraitLayout) {
            // Fixed preview size for the pre-start menu. Active display expands it later.
            (screenH - dp(24 + 48 + 58 + 240 + 20)).coerceIn(dp(240), screenW)
        } else {
            (screenH - dp(300)).coerceAtLeast(dp(160))
        }
        menuPreviewHeightPx = previewHeight

        deckController = LaptopDeck(
            this, inputBridge, virtualMouse,
            displayScale = { if (mirrorView.width > 0) mirrorSourceWidth.toFloat() / previewFitScaleWidth() else 1f },
            onCursorChanged = { showMouseCursor() },
            onNotReady = { toast("Mulai Virtual Display terlebih dahulu") },
            onAssistant = { showAssistant() },
            onExit = { stopDisplay() }
        )

        if (portraitLayout) {
            // Keep the pre-start screen limited to the three menu actions.
            // Desktop preview, navigation controls and keyboard appear only after Start.
            desktopControlRow = deckController.buildControlRow()
            desktopKeyboard = deckController.buildKeyboard()
            previewFrame.visibility = View.GONE
            desktopControlRow.visibility = View.GONE
            desktopKeyboard.visibility = View.GONE
            // Active desktop order: expanded preview, keyboard, then navigation toolbar.
            // Putting Back/Home/Recent and related controls below the keyboard frees
            // vertical space for the mirrored display above.
            column.addView(previewFrame, LinearLayout.LayoutParams(-1, previewHeight))
            column.addView(desktopKeyboard, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(8)
                bottomMargin = 0
            })
            column.addView(desktopControlRow, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(8)
                bottomMargin = dp(4)
            })
            setPreviewInputMode(inputMode)
        } else {
            val scroll = ScrollView(this).apply { overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS }
            val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            content.addView(previewFrame, LinearLayout.LayoutParams(-1, previewHeight))
            content.addView(deckController.buildControlRow(), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            content.addView(deckController.buildTouchpad(), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            content.addView(deckController.buildKeyboard(), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(8) })
            scroll.addView(content)
            column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        root.addView(column, FrameLayout.LayoutParams(-1, -1))
        buildFullscreenControls()
        setContentView(root)
    }

    private fun rounded(color: Int, radiusDp: Int, stroke: Int? = null) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    // ------------------------------------------------------------ pre-start home menu

    /** Pre-start menu: hero, permission checklist, resolution chip and a large Start button. */
    private fun buildHomeMenu(): LinearLayout {
        val menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(14), dp(4))
        }
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(24), dp(20), dp(24))
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(32, 44, 70), Color.rgb(15, 20, 32))
            ).apply { cornerRadius = dp(24).toFloat(); setStroke(dp(1), LaptopDeck.STROKE) }
        }
        hero.addView(TextView(this).apply {
            text = "🖥️"; textSize = 34f; gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(10))
        })
        hero.addView(TextView(this).apply {
            text = "Display Virtual"; textSize = 22f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(LaptopDeck.TEXT); gravity = Gravity.CENTER
        })
        hero.addView(TextView(this).apply {
            text = "Ubah HP jadi desktop — layar virtual, touchpad & keyboard gaya laptop"
            textSize = 12f; setTextColor(LaptopDeck.TEXT_DIM); gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), 0)
        })
        hero.addView(TextView(this).apply {
            text = "▶  Mulai Display"; textSize = 15f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(LaptopDeck.ACCENT, 16)
            setOnClickListener { startDisplay() }
        }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(16) })
        menu.addView(hero)

        val prep = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(6))
            background = rounded(LaptopDeck.PANEL, 18, LaptopDeck.STROKE)
        }
        prep.addView(TextView(this).apply {
            text = "Persiapan"; textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(LaptopDeck.TEXT); setPadding(dp(2), 0, 0, dp(8))
        })
        fun statusDot() = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { gravity = Gravity.CENTER_VERTICAL } }
        fun row(dot: View, title: String, subtitle: String, open: () -> Unit) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(LaptopDeck.KEY, 14)
            isClickable = true
            setOnClickListener { open() }
            addView(dot)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = title; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setTextColor(LaptopDeck.TEXT)
                })
                addView(TextView(context).apply {
                    text = subtitle; textSize = 11f; setTextColor(LaptopDeck.TEXT_DIM)
                })
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
            addView(TextView(context).apply {
                text = "›"; textSize = 18f; setTextColor(LaptopDeck.TEXT_DIM)
            })
        }

        shizukuDot = statusDot()
        prep.addView(row(shizukuDot, "Shizuku", "Jalankan lewat wireless debugging atau ADB") {
            if (Shizuku.pingBinder()) {
                if (!ShizukuShell.granted()) Shizuku.requestPermission(requestCode) else toast("Shizuku sudah diizinkan")
            } else toast("Buka aplikasi Shizuku dan mulai service-nya dulu")
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        overlayDot = statusDot()
        prep.addView(row(overlayDot, "Tampil di atas aplikasi", "Izin overlay untuk jendela desktop virtual") {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } else toast("Izin overlay sudah aktif")
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        accessDot = statusDot()
        prep.addView(row(accessDot, "Layanan Accessibility", "Untuk menampung UI desktop di atas overlay") {
            if (!isAccessibilityEnabled()) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } else toast("Accessibility sudah aktif")
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        resChip = TextView(this).apply {
            text = ""; textSize = 12f; setTextColor(LaptopDeck.TEXT)
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            background = rounded(LaptopDeck.KEY, 12, LaptopDeck.STROKE)
            isClickable = true
            setOnClickListener { showCustomDisplayDialog() }
        }
        prep.addView(resChip, LinearLayout.LayoutParams(-1, dp(38)).apply { topMargin = dp(2); bottomMargin = dp(4) })
        menu.addView(prep, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        menu.addView(TextView(this).apply {
            text = "Setelah mulai, desktop muncul di layar virtual — kendalikan dengan touchpad & keyboard di bawah."
            textSize = 11f; setTextColor(LaptopDeck.TEXT_DIM); gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(4))
        })
        return menu
    }

    private fun statusDotColor(ok: Boolean, pending: Boolean) = when {
        ok -> Color.rgb(74, 222, 128)
        pending -> Color.rgb(250, 204, 21)
        else -> Color.rgb(248, 113, 113)
    }

    private fun refreshHomePanel() {
        if (!::homeMenu.isInitialized) return
        val shizukuConnected = ShizukuShell.available()
        val shizukuOk = shizukuConnected && ShizukuShell.granted()
        shizukuDot.background = rounded(statusDotColor(shizukuOk, shizukuConnected && !shizukuOk), 5)
        val overlayOk = Settings.canDrawOverlays(this)
        overlayDot.background = rounded(statusDotColor(overlayOk, false), 5)
        val accessOk = isAccessibilityEnabled()
        accessDot.background = rounded(statusDotColor(accessOk, false), 5)
        resChip.text = "Resolusi: ${customWidth}×${customHeight} · ${customDpi} DPI"
    }

    // ------------------------------------------------------------ fullscreen + assistant

    private fun buildFullscreenControls() {
        fullscreenToggle = TextView(this).apply {
            text = "⋯"; textSize = 20f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = rounded(Color.argb(150, 20, 24, 36), 20)
            alpha = 0.75f
            visibility = View.GONE
            contentDescription = "Kontrol layar penuh"
            setOnClickListener {
                fullscreenBar.visibility = if (fullscreenBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                uiHandler.removeCallbacks(hideFullscreenBar)
                uiHandler.postDelayed(hideFullscreenBar, 5000)
            }
        }
        root.addView(fullscreenToggle, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(14); rightMargin = dp(14)
        })
        fullscreenBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = rounded(Color.argb(215, 18, 22, 34), 16, LaptopDeck.STROKE)
            visibility = View.GONE
        }
        fun barButton(label: String, run: () -> Unit) = TextView(this).apply {
            text = label; textSize = 12f; gravity = Gravity.CENTER
            setTextColor(LaptopDeck.TEXT)
            setPadding(dp(12), 0, dp(12), 0)
            background = rounded(LaptopDeck.KEY, 10)
            setOnClickListener {
                run()
                uiHandler.removeCallbacks(hideFullscreenBar)
                uiHandler.postDelayed(hideFullscreenBar, 5000)
            }
        }
        val navKey = { code: Int -> { if (inputBridge.ready) inputBridge.pressKey(code) } }
        fullscreenBar.addView(barButton("Back", navKey(android.view.KeyEvent.KEYCODE_BACK)), LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(5) })
        fullscreenBar.addView(barButton("Home", navKey(android.view.KeyEvent.KEYCODE_HOME)), LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(5) })
        fullscreenBar.addView(barButton("Recent", navKey(android.view.KeyEvent.KEYCODE_APP_SWITCH)), LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(5) })
        fullscreenBar.addView(barButton("⟲ Putar") { setFullscreen(if (fullscreenMode == 2) 1 else 2) }, LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(5) })
        fullscreenBar.addView(barButton("⌨ Ketik") { toggleTypingPanel() }, LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(5) })
        fullscreenBar.addView(barButton("Keluar layar penuh") { setFullscreen(0) }.apply {
            background = rounded(LaptopDeck.ACCENT, 10)
        }, LinearLayout.LayoutParams(-2, dp(36)))
        root.addView(fullscreenBar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(62); rightMargin = dp(14)
        })
    }

    /** Asisten menu: in-overlay sheet (no window switch, so nothing touches the desktop by accident). */
    private fun showAssistant() {
        if (assistantSheet != null) { closeAssistant(); return }
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            isClickable = true
            setOnClickListener { closeAssistant() }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = rounded(LaptopDeck.PANEL, 22, LaptopDeck.STROKE)
            isClickable = true
        }
        panel.addView(TextView(this).apply {
            text = "✦  Asisten"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(LaptopDeck.TEXT); setPadding(dp(2), 0, 0, dp(10))
        })
        fun item(title: String, subtitle: String, run: () -> Unit) {
            panel.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = rounded(LaptopDeck.KEY, 14)
                addView(TextView(context).apply { text = title; textSize = 14f; setTextColor(LaptopDeck.TEXT); typeface = Typeface.DEFAULT_BOLD })
                addView(TextView(context).apply { text = subtitle; textSize = 11f; setTextColor(LaptopDeck.TEXT_DIM) })
                setOnClickListener { closeAssistant(); run() }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
        item("Layar penuh · Portrait", "Desktop memenuhi layar tegak, sentuh langsung") { setFullscreen(1) }
        item("Layar penuh · Landscape", "Desktop memenuhi layar mendatar, cocok untuk game") { setFullscreen(2) }
        item(if (keepStatusBar) "Status bar Android: Tampil ✓" else "Status bar Android: Disembunyikan",
            "Jam, baterai & notifikasi HP tetap terlihat di atas desktop") {
            keepStatusBar = !keepStatusBar
            DisplayAccessibilityService.instance?.setHostStatusBar(keepStatusBar)
            applyRootPadding()
            toast(if (keepStatusBar) "Status bar ditampilkan" else "Status bar disembunyikan")
        }
        item("Mode input: ${if (inputMode == "touch") "Touchscreen" else "Mouse / Touchpad"}",
            "Pilih sentuh langsung atau gerakan mouse di atas layar") { showInputModePicker() }
        item("Resolusi & DPI: ${customWidth}×${customHeight} · ${customDpi} DPI",
            "Atur ukuran desktop virtual dan simpan sebagai konfigurasi") { showCustomDisplayDialog() }
        item("Pengaturan & log", "Izin Shizuku, Accessibility, Log diagnosis") { showSettings() }
        scrim.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply {
            leftMargin = dp(18); rightMargin = dp(18)
        })
        root.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        assistantSheet = scrim
    }

    // ------------------------------------------------------------ in-overlay sheets
    // AlertDialogs never appear above the accessibility overlay, so settings reachable
    // while the desktop is hosted are presented as sheets inside our own window.

    private fun showOverlaySheet(title: String, content: View, input: Boolean = false) {
        closeOverlaySheet()
        overlaySheetHasInput = input
        if (input) {
            DisplayAccessibilityService.instance?.setHostInput(true)
            if (uiHosted && portraitDeck && fullscreenMode == 0) hideDeckForTyping(true)
        }
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0))
            isClickable = true
            setOnClickListener { closeOverlaySheet() }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = rounded(LaptopDeck.PANEL, 22, LaptopDeck.STROKE)
            isClickable = true
        }
        panel.addView(TextView(this).apply {
            text = "✦  $title"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(LaptopDeck.TEXT); setPadding(dp(2), 0, 0, dp(10))
        })
        panel.addView(content)
        scrim.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply {
            leftMargin = dp(18); rightMargin = dp(18)
        })
        root.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        overlaySheet = scrim
        if (input) {
            scrim.post {
                val edit = findFirstEditText(scrim) ?: return@post
                edit.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.showSoftInput(edit, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun closeOverlaySheet() {
        overlaySheet?.let { root.removeView(it) }
        overlaySheet = null
        if (overlaySheetHasInput) {
            overlaySheetHasInput = false
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.hideSoftInputFromWindow(root.windowToken, 0)
            DisplayAccessibilityService.instance?.setHostInput(false)
            if (uiHosted && portraitDeck && fullscreenMode == 0) hideDeckForTyping(false)
        }
    }

    /** The custom deck would sit under the Android IME while typing; hide it temporarily. */
    private fun hideDeckForTyping(hide: Boolean) {
        if (!::desktopKeyboard.isInitialized) return
        desktopKeyboard.visibility = if (hide) View.GONE else View.VISIBLE
        desktopControlRow.visibility = if (hide) View.GONE else View.VISIBLE
    }

    private fun findFirstEditText(view: View): android.widget.EditText? {
        if (view is android.widget.EditText) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findFirstEditText(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun sheetItem(title: String, subtitle: String, run: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = rounded(LaptopDeck.KEY, 14)
        isClickable = true
        setOnClickListener { closeOverlaySheet(); run() }
        addView(TextView(context).apply {
            text = title; textSize = 14f; setTextColor(LaptopDeck.TEXT); typeface = Typeface.DEFAULT_BOLD
        })
        addView(TextView(context).apply {
            text = subtitle; textSize = 11f; setTextColor(LaptopDeck.TEXT_DIM)
        })
    }

    private fun sheetButton(label: String, primary: Boolean, run: () -> Unit): View = TextView(this).apply {
        text = label; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = rounded(if (primary) LaptopDeck.ACCENT else LaptopDeck.PANEL, 12, if (primary) null else LaptopDeck.STROKE)
        isClickable = true
        setOnClickListener { run() }
    }

    private fun showInputModePicker() {
        if (uiHosted) {
            val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            content.addView(sheetItem("Touchscreen langsung", "Sentuh desktop secara langsung seperti layar HP") {
                inputMode = "touch"; setPreviewInputMode(inputMode)
                addLog("INPUT_MODE", "Mode input diubah menjadi touch")
                toast("Mode touchscreen aktif")
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            content.addView(sheetItem("Mouse / touchpad di atas preview", "Gerakan mouse muncul di atas desktop") {
                inputMode = "mouse"; setPreviewInputMode(inputMode)
                addLog("INPUT_MODE", "Mode input diubah menjadi mouse")
                toast("Mode mouse aktif")
            }, LinearLayout.LayoutParams(-1, -2))
            showOverlaySheet("Mode input", content)
            return
        }
        val labels = arrayOf("Touchscreen langsung", "Mouse / touchpad di atas preview")
        val current = if (inputMode == "touch") 0 else 1
        android.app.AlertDialog.Builder(this).setTitle("Mode input")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                inputMode = if (which == 0) "touch" else "mouse"
                setPreviewInputMode(inputMode)
                addLog("INPUT_MODE", "Mode input diubah menjadi $inputMode")
                dialog.dismiss()
                toast(if (inputMode == "touch") "Mode touchscreen aktif" else "Mode mouse aktif")
            }.setNegativeButton("Batal", null).show()
    }

    private fun setPreviewInputMode(mode: String) {
        if (!::mirrorView.isInitialized || !::deckController.isInitialized) return
        if (mode == "mouse") {
            deckController.bindMouseGestures(mirrorView)
            addLog("INPUT_MODE", "Gesture mouse aktif langsung di atas preview")
        } else {
            mirrorView.setOnTouchListener { view, event ->
                view.parent?.requestDisallowInterceptTouchEvent(true)
                handlePreviewTouch(event)
            }
            addLog("INPUT_MODE", "Input touchscreen langsung aktif")
        }
    }

    private fun buildDisplayForm(): Pair<LinearLayout, Triple<android.widget.EditText, android.widget.EditText, android.widget.EditText>> {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        fun field(label: String, value: Int): android.widget.EditText {
            form.addView(TextView(this).apply { text = label; setTextColor(LaptopDeck.TEXT); textSize = 12f })
            return android.widget.EditText(this).apply {
                setSingleLine(true)
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(value.toString())
                setTextColor(LaptopDeck.TEXT)
                setHintTextColor(LaptopDeck.TEXT_DIM)
                form.addView(this, LinearLayout.LayoutParams(-1, dp(46)))
            }
        }
        val widthField = field("Lebar (px)", customWidth)
        val heightField = field("Tinggi (px)", customHeight)
        val dpiField = field("Density (DPI)", customDpi)
        return form to Triple(widthField, heightField, dpiField)
    }

    private fun saveDisplayConfig(w: Int?, h: Int?, dpi: Int?): Boolean {
        if (w == null || h == null || dpi == null || w !in 480..2560 ||
            h !in 480..2560 || dpi !in 120..480) {
            toast("Resolusi 480–2560 px dan DPI 120–480")
            return false
        }
        uiPrefs.edit().putInt("custom_width", w).putInt("custom_height", h)
            .putInt("custom_dpi", dpi).apply()
        addLog("DISPLAY_CONFIG", "Konfigurasi disimpan ${w}x${h}/${dpi}; berlaku saat Start berikutnya")
        toast("Resolusi & DPI disimpan. Mulai ulang Virtual Display untuk menerapkan.")
        return true
    }

    private fun showCustomDisplayDialog() {
        if (uiHosted) {
            val (form, fields) = buildDisplayForm()
            val (widthField, heightField, dpiField) = fields
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(20), dp(8), dp(20), dp(4))
            }
            actions.addView(sheetButton("Simpan", true) {
                if (saveDisplayConfig(widthField.text.toString().toIntOrNull(),
                        heightField.text.toString().toIntOrNull(), dpiField.text.toString().toIntOrNull())) {
                    closeOverlaySheet()
                }
            }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) })
            actions.addView(sheetButton("Batal", false) { closeOverlaySheet() }, LinearLayout.LayoutParams(0, dp(44), 1f))
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(form)
                addView(actions)
            }
            showOverlaySheet("Resolusi & DPI Virtual", content, input = true)
            return
        }
        val (form, fields) = buildDisplayForm()
        val (widthField, heightField, dpiField) = fields
        val dialog = android.app.AlertDialog.Builder(this).setTitle("Resolusi & DPI Virtual")
            .setView(form).setPositiveButton("Simpan", null).setNegativeButton("Batal", null).create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (saveDisplayConfig(widthField.text.toString().toIntOrNull(),
                        heightField.text.toString().toIntOrNull(), dpiField.text.toString().toIntOrNull())) {
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun closeAssistant() {
        assistantSheet?.let { root.removeView(it) }
        assistantSheet = null
    }

    /**
     * Fullscreen: the virtual display gets the phone's aspect ratio (wm size -d, no display
     * re-creation so open apps stay), the preview fills the whole screen and touch goes
     * straight to the desktop. Landscape locks the overlay orientation to landscape.
     */
    private fun setFullscreen(mode: Int) {
        if (mode == fullscreenMode) return
        val id = displayId
        if (mode != 0 && (id < 0 || !inputBridge.ready)) { toast("Mulai Virtual Display terlebih dahulu"); return }
        val real = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(real)
        val short = minOf(real.widthPixels, real.heightPixels)
        val long = maxOf(real.widthPixels, real.heightPixels)
        val targetShort = ((short * 0.75f).toInt().coerceIn(720, 1080)) and 1.inv()
        val targetLong = ((targetShort.toLong() * long / short).toInt()) and 1.inv()
        val command = when (mode) {
            1 -> "wm size ${targetShort}x$targetLong -d $id"
            2 -> "wm size ${targetLong}x$targetShort -d $id"
            else -> "wm size reset -d $id"
        }
        if (fullscreenBusy) return
        fullscreenBusy = true
        // Detach the mirror first: resizing a display while its mirror layer is attached
        // can crash SurfaceFlinger on some ROMs (looks like a soft reboot).
        virtualMouse.releaseAll()
        mirrorController.release()
        Thread {
            val result = if (id >= 0) runCatching { ShizukuShell.run(command) } else Result.success("")
            result.onFailure { addLog("FULLSCREEN_ERROR", it.message ?: "wm size gagal") }
            Thread.sleep(350)
            runOnUiThread {
                fullscreenBusy = false
                addLog("FULLSCREEN", "mode=$mode cmd=$command")
                applyFullscreenLayout(mode)
            }
        }.start()
    }

    // ------------------------------------------------------------ typing panel (fullscreen)

    private var typingPanel: LinearLayout? = null
    private var typingLast = ""

    /**
     * The Android IME cannot appear over an accessibility overlay unless the host window
     * is focusable and fitted above the IME inset. While the typing panel is open the
     * custom deck is already hidden (fullscreen), and typed text is forwarded to the
     * virtual display through the input bridge — no clash with the custom keyboard.
     */
    private fun toggleTypingPanel() {
        if (typingPanel != null) { closeTypingPanel(); return }
        DisplayAccessibilityService.instance?.setHostInput(true)
        val edit = android.widget.EditText(this).apply {
            hint = "Ketik di sini, teks masuk ke desktop…"
            setSingleLine(true)
            setTextColor(LaptopDeck.TEXT); setHintTextColor(LaptopDeck.TEXT_DIM)
            background = rounded(LaptopDeck.KEY, 12)
            setPadding(dp(12), 0, dp(12), 0)
        }
        attachTypingForwarder(edit)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = rounded(Color.argb(230, 18, 22, 34), 16, LaptopDeck.STROKE)
        }
        panel.addView(edit, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        panel.addView(sheetButton("Tutup", false) { closeTypingPanel() }, LinearLayout.LayoutParams(-2, dp(44)))
        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            leftMargin = dp(12); rightMargin = dp(12); bottomMargin = dp(60)
        })
        typingPanel = panel
        panel.post {
            edit.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(edit, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun closeTypingPanel() {
        typingPanel?.let { root.removeView(it) }
        typingPanel = null
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(root.windowToken, 0)
        DisplayAccessibilityService.instance?.setHostInput(false)
    }

    /** Forward text deltas (words from suggestions included) and backspace to the desktop. */
    private fun attachTypingForwarder(edit: android.widget.EditText) {
        typingLast = ""
        edit.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable) {
                val now = s.toString()
                var common = 0
                val min = minOf(typingLast.length, now.length)
                while (common < min && typingLast[common] == now[common]) common++
                repeat(typingLast.length - common) {
                    if (inputBridge.ready) inputBridge.pressKey(android.view.KeyEvent.KEYCODE_DEL)
                }
                for (ch in now.substring(common)) {
                    if (!inputBridge.ready) break
                    if (ch == '\n') inputBridge.pressKey(android.view.KeyEvent.KEYCODE_ENTER)
                    else inputBridge.typeChar(ch)
                }
                typingLast = now
            }
        })
    }

    private fun applyFullscreenLayout(mode: Int) {
        closeTypingPanel()
        val wasFull = fullscreenMode != 0
        fullscreenMode = mode
        virtualMouse.releaseAll()
        pointerVisible = false
        pointerOverlay.visibility = View.GONE
        // The source size changes, so rebuild the mirror once the preview surface is recreated.
        mirrorController.release()
        if (mode != 0 && !wasFull) {
            previewHome = previewFrame.parent as? ViewGroup
            previewHomeIndex = previewHome?.indexOfChild(previewFrame) ?: 0
            previewHomeParams = previewFrame.layoutParams
            previewHome?.removeView(previewFrame)
            previewFrame.background = null
            previewFrame.setBackgroundColor(Color.BLACK)
            root.addView(previewFrame, 0, FrameLayout.LayoutParams(-1, -1))
            column.visibility = View.GONE
        } else if (mode == 0 && wasFull) {
            root.removeView(previewFrame)
            previewFrame.background = rounded(Color.rgb(5, 8, 14), 22, LaptopDeck.STROKE)
            previewHome?.addView(previewFrame, previewHomeIndex, previewHomeParams ?: LinearLayout.LayoutParams(-1, dp(300)))
            column.visibility = View.VISIBLE
        }
        fullscreenToggle.visibility = if (mode != 0) View.VISIBLE else View.GONE
        fullscreenBar.visibility = View.GONE
        fullscreenToggle.bringToFront(); fullscreenBar.bringToFront()
        applyRootPadding()
        val orientation = when (mode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> deckOrientation
        }
        DisplayAccessibilityService.instance?.setHostOrientation(orientation)
        requestedOrientation = orientation
        val id = pendingMirrorDisplayId
        if (id >= 0) mirrorView.postDelayed({ if (!mirrorController.isAttached()) attachPendingMirror(id) }, 450)
        if (mode != 0) toast(if (mode == 2) "Layar penuh landscape • ketuk ⋯ untuk kontrol" else "Layar penuh portrait • ketuk ⋯ untuk kontrol")
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(10), dp(9), dp(10), dp(9))
        setBackgroundColor(Color.rgb(22, 29, 42))
    }
    private fun action(label: String, primary: Boolean = false, run: () -> Unit) = TextView(this).apply {
        text = label; textSize = 12f; gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        background = rounded(if (primary) LaptopDeck.ACCENT else LaptopDeck.PANEL, 12, if (primary) null else LaptopDeck.STROKE)
        setOnClickListener { run() }
    }

    private fun startDisplay() {
        addLog("DISPLAY", "Start diminta; binder=" + ShizukuShell.available() + ", izin=" + ShizukuShell.granted())
        if (!isAccessibilityEnabled()) {
            addLog("ACCESSIBILITY_REQUIRED", "Start ditahan agar jendela mini tidak tertinggal; layanan Accessibility belum aktif")
            toast("Aktifkan Accessibility Display Virtual terlebih dahulu")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (!ShizukuShell.available()) { showSettings(); toast("Jalankan Shizuku terlebih dahulu"); return }
        if (!ShizukuShell.granted()) { Shizuku.requestPermission(requestCode); return }
        bindMirrorUserService()
        Thread {
            // Lets the app remove a leftover overlay display by itself after a crash/reboot.
            runCatching { ShizukuShell.run("pm grant $packageName android.permission.WRITE_SECURE_SETTINGS") }
                .onFailure { addLog("SAFETY", "Grant WRITE_SECURE_SETTINGS gagal: " + it.message) }
            SafetyCleanup.sessionActive = true
            val result = runCatching {
                addLog("DISPLAY", "Membuat overlay portrait 720x900/200 dengan dukungan system decorations")
                val overlaySpec = "${customWidth}x${customHeight}/${customDpi},should_show_system_decorations"
                val commandResult = ShizukuShell.run("settings put global overlay_display_devices '$overlaySpec'")
                addLog("DISPLAY_CONFIG", "Overlay tersimpan: $overlaySpec")
                addLog("SHELL", "Set overlay display selesai; output=" + commandResult.ifBlank { "(kosong)" })
                Thread.sleep(1200)
                val allExternal = dm.displays.filter { it.displayId != 0 }
                addLog("DISPLAY", "DisplayManager: " + allExternal.joinToString { "id=" + it.displayId + ", name=" + it.name })
                val overlay = allExternal.firstOrNull { it.name.contains("Overlay", true) }
                    ?: allExternal.singleOrNull()
                displayId = overlay?.displayId ?: -1
                // Clear a forced size remembered from a previous fullscreen session.
                if (displayId >= 0) runCatching { ShizukuShell.run("wm size reset -d $displayId") }
                displayId
            }
            runOnUiThread {
                result.onSuccess { id ->
                    preview.text = ""
                    preview.visibility = View.GONE
                    if (id < 0) addLog("PREVIEW", "Display belum terdeteksi; lihat Log Diagnosis.")
                    if (id >= 0) {
                        pendingMirrorDisplayId = id
                        hostUiInOverlay()
                        mirrorView.post { if (mirrorView.holder.surface.isValid) attachPendingMirror(id) }
                    }
                    refreshStatus()
                }.onFailure { addLog("DISPLAY_ERROR", it.message ?: "Gagal membuat display"); preview.visibility = View.GONE; refreshStatus() }
            }
        }.start()
    }

    private fun stopDisplay() {
        addLog("DISPLAY", "Stop diminta; izin=" + ShizukuShell.granted())
        if (!ShizukuShell.granted()) { showSettings(); return }
        // Safe shutdown order (prevents SystemUI/SurfaceFlinger crashes):
        // 1) detach mirror + input, 2) close apps on the overlay display,
        // 3) reset its size, 4) only then remove the display.
        virtualMouse.releaseAll()
        mirrorController.release()
        val service = mirrorUserService
        Thread {
            val oldId = displayId
            val result = runCatching {
                if (oldId >= 0 && service != null && service.isBinderAlive) {
                    addLog("SAFETY", clearDisplayTasks(service, oldId))
                    Thread.sleep(400)
                }
                if (oldId >= 0) runCatching { ShizukuShell.run("wm size reset -d $oldId") }
                val output = ShizukuShell.run("settings put global overlay_display_devices null")
                addLog("SHELL", "Reset overlay_display_devices selesai; output=" + output.ifBlank { "(kosong)" })
                Thread.sleep(450)
                displayId = -1
                SafetyCleanup.sessionActive = false
            }
            runOnUiThread {
                result.onSuccess {
                pendingMirrorDisplayId = -1
                closeAssistant()
                closeOverlaySheet()
                closeTypingPanel()
                if (fullscreenMode != 0) applyFullscreenLayout(0)
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                virtualMouse.releaseAll()
                pointerVisible = false
                pointerOverlay.visibility = View.GONE
                mirrorController.release()
                returnUiToActivity()
                preview.text = "Virtual Display dihentikan"
                // Bring the app's own pre-start control menu back to display 0.
                // Do not let Android resume the last task that was running on Overlay Display.
                startActivity(Intent(this@MainActivity, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                })
                if (mirrorUserService != null) {
                    runCatching { Shizuku.unbindUserService(mirrorServiceArgs, mirrorServiceConnection, true) }
                    mirrorUserService = null
                }
                toast("Display dihentikan")
            }
                    .onFailure { toast(it.message ?: "Gagal menghentikan display") }
                refreshStatus()
            }
        }.start()
    }

    private fun showSettings() {
        if (uiHosted) { showSettingsSheet(); return }
        returnUiToActivity()
        var skipRehost = false
        val items = arrayOf("Izin Shizuku / ADB", "Izin tampil di atas aplikasi (Overlay)", "Aktifkan Accessibility", "Refresh status izin", "Log diagnosis • salin / hapus")
        android.app.AlertDialog.Builder(this).setTitle("Pengaturan & Perizinan").setItems(items) { _, which ->
            when (which) {
                0 -> if (Shizuku.pingBinder()) { if (!ShizukuShell.granted()) { skipRehost = true; Shizuku.requestPermission(requestCode) } else toast("Shizuku sudah diizinkan") } else toast("Buka aplikasi Shizuku dan mulai service")
                1 -> { skipRehost = true; startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
                2 -> { skipRehost = true; startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                3 -> refreshStatus()
                4 -> { skipRehost = true; showDiagnosticLog() }
            }
        }.setNegativeButton("Tutup", null)
            .setOnDismissListener { if (!skipRehost && displayId >= 0) hostUiInOverlay() }
            .show()
    }

    /** Settings as an in-overlay sheet; only system screens (permissions) leave the desktop. */
    private fun showSettingsSheet() {
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun add(title: String, subtitle: String, run: () -> Unit) =
            content.addView(sheetItem(title, subtitle, run), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        add("Izin Shizuku / ADB", "Minta izin Shizuku atau cek koneksinya") {
            if (Shizuku.pingBinder()) {
                if (!ShizukuShell.granted()) { returnUiToActivity(); Shizuku.requestPermission(requestCode) }
                else toast("Shizuku sudah diizinkan")
            } else toast("Buka aplikasi Shizuku dan mulai service")
        }
        add("Izin tampil di atas aplikasi (Overlay)", "Buka layar izin overlay sistem") {
            returnUiToActivity()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        add("Aktifkan Accessibility", "Buka layar Accessibility sistem") {
            returnUiToActivity()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        add("Refresh status izin", "Periksa ulang Shizuku, overlay dan accessibility") { refreshStatus() }
        add("Log diagnosis • salin / hapus", "Lihat, salin atau bersihkan log", run = { showDiagnosticLog() })
        showOverlaySheet("Pengaturan & Perizinan", content)
    }


    private fun setDisplayImePolicy(id: Int, policy: Int) {
        val service = mirrorUserService?.takeIf { it.isBinderAlive } ?: return
        runCatching {
            val data = android.os.Parcel.obtain()
            val reply = android.os.Parcel.obtain()
            try {
                data.writeInterfaceToken("com.kerenpandi.displayvirtual.IDisplayMirrorUserService")
                data.writeInt(id)
                data.writeInt(policy)
                check(service.transact(4, data, reply, 0)) { "UserService tidak menerima kebijakan IME" }
                reply.readException()
                addLog("IME_POLICY", "Display=$id policy=$policy diterapkan; keyboard Android tetap aktif di display utama.")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }.onFailure { addLog("IME_POLICY_ERROR", android.util.Log.getStackTraceString(it)) }
    }

    private fun clearDisplayTasks(service: IBinder, id: Int): String {
        val data = android.os.Parcel.obtain()
        val reply = android.os.Parcel.obtain()
        return try {
            data.writeInterfaceToken(InputBridge.DESCRIPTOR)
            data.writeInt(id)
            service.transact(5, data, reply, 0)
            reply.readException()
            val removed = reply.readInt()
            val err = reply.readString().orEmpty()
            if (removed >= 0) "Menutup $removed task di display=$id sebelum display dihapus"
            else "Gagal menutup task display=$id: " + err.take(600)
        } catch (t: Throwable) {
            "Gagal menutup task display=$id: " + t.message
        } finally {
            data.recycle(); reply.recycle()
        }
    }

    private fun bindMirrorUserService() {
        if (mirrorUserService?.isBinderAlive == true) return
        try {
            addLog("MIRROR_SERVICE", "Memulai UserService dengan identitas Shizuku shell")
            Shizuku.bindUserService(mirrorServiceArgs, mirrorServiceConnection)
        } catch (t: Throwable) {
            addLog("MIRROR_SERVICE_ERROR", android.util.Log.getStackTraceString(t))
            toast("Gagal memulai Shizuku UserService")
        }
    }

    private fun attachPendingMirror(id: Int) {
        if (pendingMirrorDisplayId != id || !mirrorView.holder.surface.isValid || mirrorController.isAttached()) return
        val service = mirrorUserService
        if (service == null || !service.isBinderAlive) {
            preview.text = ""
            preview.visibility = View.GONE
            addLog("MIRROR_WAIT", "Display=$id menunggu binder UserService")
            return
        }
        // Keep Android's IME hidden only on this virtual display. Gboard remains
        // installed and available normally on the phone's primary display.
        setDisplayImePolicy(id, 2)
        val display = dm.getDisplay(id)
        val metrics = android.util.DisplayMetrics()
        if (display == null) {
            addLog("MIRROR_ERROR", "Display $id hilang sebelum mirror dipasang")
            return
        }
        display.getRealMetrics(metrics)
        addLog("MIRROR_GEOMETRY", "Source=${metrics.widthPixels}x${metrics.heightPixels}; target=${mirrorView.width}x${mirrorView.height}")
        mirrorSourceWidth = metrics.widthPixels
        mirrorSourceHeight = metrics.heightPixels
        virtualMouse.width = metrics.widthPixels
        virtualMouse.height = metrics.heightPixels
        virtualMouse.x = metrics.widthPixels / 2f
        virtualMouse.y = metrics.heightPixels / 2f
        val attached = mirrorController.attach(
            id, mirrorView, service, metrics.widthPixels, metrics.heightPixels,
            fillWidth = cropPreview()
        )
        preview.visibility = View.GONE
        if (attached) addLog("PREVIEW_INPUT", "Preview siap menerima tap/drag; cursor overlay aktif")
        else addLog("MIRROR_ERROR", "Mirror gagal dipasang untuk display=$id; periksa Log Diagnosis.")
    }

    /** Direct touchscreen on the preview: full multi-touch, sent in real time. */
    private fun handlePreviewTouch(event: MotionEvent): Boolean {
        if (!inputBridge.ready || mirrorView.width <= 0) return true
        if (virtualMouse.pressed) return true
        if (event.actionMasked == MotionEvent.ACTION_DOWN && pointerVisible) {
            pointerVisible = false
            pointerOverlay.visibility = View.GONE
        }
        val scale = previewScale()
        val left = (mirrorView.width - mirrorSourceWidth * scale) / 2f
        val top = (mirrorView.height - mirrorSourceHeight * scale) / 2f
        val copy = MotionEvent.obtain(event)
        try {
            val matrix = android.graphics.Matrix().apply {
                postTranslate(-left, -top)
                postScale(1f / scale, 1f / scale)
            }
            copy.transform(matrix)
            copy.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            inputBridge.motion(copy)
        } finally {
            copy.recycle()
        }
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val end = previewToDisplay(event.x, event.y)
            virtualMouse.x = end.first.toFloat(); virtualMouse.y = end.second.toFloat()
        }
        return true
    }

    // Portrait preview uses center-crop: fill the complete width instead of
    // letterboxing the square virtual display with empty side margins.
    private fun previewScale(): Float {
        if (mirrorView.width <= 0 || mirrorView.height <= 0) return 1f
        val widthScale = mirrorView.width.toFloat() / mirrorSourceWidth
        val heightScale = mirrorView.height.toFloat() / mirrorSourceHeight
        return if (portraitDeck || cropPreview()) maxOf(widthScale, heightScale) else minOf(widthScale, heightScale)
    }

    /** Square desktop in the portrait deck fills the width (center crop); everything else fits fully. */
    private fun cropPreview(): Boolean =
        fullscreenMode == 0 && portraitDeck

    private fun previewFitScaleWidth(): Float = (mirrorSourceWidth * previewScale()).coerceAtLeast(1f)

    private fun showMouseCursor() {
        if (mirrorView.width <= 0) return
        val scale = previewScale()
        val left = (mirrorView.width - mirrorSourceWidth * scale) / 2f
        val top = (mirrorView.height - mirrorSourceHeight * scale) / 2f
        // Keep the whole arrow inside the preview: near the right/bottom edge the raw
        // position would push the 22x30dp view past the clipped bounds and it would vanish.
        pointerX = (left + virtualMouse.x * scale)
            .coerceIn(0f, (mirrorView.width - dp(22)).coerceAtLeast(0).toFloat())
        pointerY = (top + virtualMouse.y * scale)
            .coerceIn(0f, (mirrorView.height - dp(30)).coerceAtLeast(0).toFloat())
        pointerOverlay.translationX = pointerX
        pointerOverlay.translationY = pointerY
        if (!pointerVisible) {
            pointerVisible = true
            pointerOverlay.visibility = View.VISIBLE
        }
    }

    private fun previewToDisplay(x: Float, y: Float): Pair<Int, Int> {
        val scale = previewScale()
        val left = (mirrorView.width - mirrorSourceWidth * scale) / 2f
        val top = (mirrorView.height - mirrorSourceHeight * scale) / 2f
        val mappedX = ((x - left) / scale).toInt().coerceIn(0, mirrorSourceWidth - 1)
        val mappedY = ((y - top) / scale).toInt().coerceIn(0, mirrorSourceHeight - 1)
        return mappedX to mappedY
    }

    private fun addLog(tag: String, message: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        synchronized(diagnosticLog) {
            diagnosticLog.append("[").append(stamp).append("] ").append(tag).append(": ").append(message).append('\n')
            if (diagnosticLog.length > 60000) diagnosticLog.delete(0, diagnosticLog.length - 60000)
        }
    }

    private fun buildLogView(): TextView {
        return TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(220, 230, 240))
            setPadding(18, 12, 18, 12)
            setTextIsSelectable(true)
            val appLog = synchronized(diagnosticLog) { diagnosticLog.toString() }
            val serviceLog = getSharedPreferences("diagnostics", MODE_PRIVATE).getString("service_log", "").orEmpty()
            text = (appLog + serviceLog).ifBlank { "Belum ada log diagnosis." }
        }
    }

    private fun clearDiagnosticLog(logView: TextView) {
        synchronized(diagnosticLog) { diagnosticLog.setLength(0) }
        getSharedPreferences("diagnostics", MODE_PRIVATE).edit().remove("service_log").apply()
        addLog("LOG", "Log dibersihkan oleh pengguna")
        logView.text = synchronized(diagnosticLog) { diagnosticLog.toString() }
        toast("Log dihapus")
    }

    private fun showDiagnosticLog() {
        if (uiHosted) {
            val logView = buildLogView()
            val scroll = ScrollView(this).apply { addView(logView); setBackgroundColor(Color.rgb(8, 12, 19)) }
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(dp(20), dp(8), dp(20), dp(4))
            }
            actions.addView(sheetButton("Salin", true) {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Display Virtual diagnosis", logView.text))
                toast("Log disalin")
            }, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) })
            actions.addView(sheetButton("Hapus", false) { clearDiagnosticLog(logView) },
                LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) })
            actions.addView(sheetButton("Tutup", false) { closeOverlaySheet() }, LinearLayout.LayoutParams(0, dp(44), 1f))
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(scroll, LinearLayout.LayoutParams(-1, dp(340)))
                addView(actions)
            }
            showOverlaySheet("Log Diagnosis", content)
            return
        }
        val logView = buildLogView()
        val scroll = ScrollView(this).apply { addView(logView); setBackgroundColor(Color.rgb(8, 12, 19)) }
        val dialog = android.app.AlertDialog.Builder(this).setTitle("Log Diagnosis").setView(scroll)
            .setPositiveButton("Salin", null).setNeutralButton("Hapus", null).setNegativeButton("Tutup", null).create()
        dialog.setOnDismissListener { if (displayId >= 0) hostUiInOverlay() }
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Display Virtual diagnosis", logView.text))
                toast("Log disalin")
            }
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener { clearDiagnosticLog(logView) }
        }
        dialog.show()
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val component = ComponentName(this, DisplayAccessibilityService::class.java)
        return enabled.contains(component.flattenToShortString(), true) ||
            enabled.contains(component.flattenToString(), true)
    }

    private fun refreshStatus() {
        val sh = when {
            !ShizukuShell.available() -> "Shizuku: Binder belum terhubung"
            ShizukuShell.granted() -> "Shizuku: terhubung • izin diberikan"
            else -> "Shizuku: terhubung • izin diperlukan"
        }
        val overlay = if (Settings.canDrawOverlays(this)) "Overlay: OK" else "Overlay: perlu izin"
        val accessibility = isAccessibilityEnabled()
        status.text = sh + "   •   " + overlay + "   •   Accessibility: " + (if (accessibility) "OK" else "perlu aktif")
        refreshHomePanel()
        addLog("STATUS", sh + "; " + overlay + "; Accessibility=" + accessibility + "; displayId=" + displayId)
    }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
