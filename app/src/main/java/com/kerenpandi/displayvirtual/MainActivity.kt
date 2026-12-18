package com.kerenpandi.displayvirtual

import android.app.Activity
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ComponentName
import android.content.ServiceConnection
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
    private var mirrorSourceWidth = 1080
    private var mirrorSourceHeight = 1080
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
    private val dm by lazy { getSystemService(DISPLAY_SERVICE) as DisplayManager }
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { runOnUiThread { addLog("SHIZUKU", "Binder tersambung"); refreshStatus() } }
    private val binderDeadListener = Shizuku.OnBinderDeadListener { runOnUiThread { mirrorUserService = null; addLog("SHIZUKU", "Binder terputus"); refreshStatus() } }
    private var mirrorUserService: IBinder? = null
    private val mirrorServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, DisplayMirrorUserService::class.java))
            .processNameSuffix("display-mirror")
            .tag("display-virtual-wms-mirror")
            .version(3)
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
        window.statusBarColor = Color.rgb(15, 20, 30)
        window.navigationBarColor = Color.rgb(15, 20, 30)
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
                if (id >= 0 && !mirrorController.isAttached()) attachPendingMirror(id)
            }
            override fun surfaceDestroyed(holder: android.view.SurfaceHolder) { mirrorController.release() }
        })
        addLog("APP", "Aplikasi dimulai; SDK=" + android.os.Build.VERSION.SDK_INT)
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
        root.setPadding(0, systemBarHeight("status_bar_height"), 0, systemBarHeight("navigation_bar_height"))
        val ok = service.showHost(root)
        if (!ok) {
            settingsButton.visibility = View.VISIBLE
            root.setPadding(0, 0, 0, 0)
            setContentView(root)
            addLog("HOST_ERROR", "Gagal memindahkan UI ke accessibility overlay")
            return false
        }
        uiHosted = true
        addLog("HOST", "UI dipindah ke accessibility overlay; Overlay #1 tertutup")
        return true
    }

    private fun returnUiToActivity() {
        if (!uiHosted) return
        DisplayAccessibilityService.instance?.removeHost(root)
        (root.parent as? android.view.ViewGroup)?.removeView(root)
        root.setPadding(0, 0, 0, 0)
        uiHosted = false
        settingsButton.visibility = View.VISIBLE
        if (!isFinishing && !isDestroyed) setContentView(root)
        addLog("HOST", "UI dikembalikan ke activity")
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
        root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(15, 20, 30)) }
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val portraitLayout = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (portraitLayout) setPadding(0, 0, 0, dp(4))
            else setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        settingsButton = TextView(this).apply {
            text = "⚙"; textSize = 21f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(48, 92, 160))
            contentDescription = "Pengaturan"
            setOnClickListener { showSettings() }
        }
        if (portraitLayout) {
            header.addView(action("MULAI DISPLAY") { startDisplay() },
                LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(5) })
            header.addView(action("STOP") { stopDisplay() },
                LinearLayout.LayoutParams(dp(76), dp(42)).apply { marginEnd = dp(7) })
        }
        header.addView(settingsButton, LinearLayout.LayoutParams(dp(42), dp(42)))
        column.addView(header)
        status = TextView(this).apply {
            textSize = 11f; setTextColor(Color.rgb(160, 180, 205))
            setPadding(0, dp(4), 0, dp(8))
        }
        column.addView(status)
        if (portraitLayout) {
            header.visibility = View.VISIBLE
            status.visibility = View.GONE
            header.setPadding(dp(7), dp(2), dp(7), dp(2))
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = portraitLayout
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val screenCard = panel().apply {
            if (portraitLayout) {
                setPadding(0, 0, 0, 0)
                setBackgroundColor(Color.BLACK)
            }
        }
        if (!portraitLayout) screenCard.addView(TextView(this).apply {
            text = "VIRTUAL DISPLAY  •  PREVIEW  •  1080 × 1080"
            setTextColor(Color.rgb(160, 195, 255)); textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        })
        val previewFrame = FrameLayout(this).apply { setBackgroundColor(Color.rgb(5, 8, 14)) }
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
                super.onDraw(canvas)
                if (!pointerVisible) return
                canvas.save()
                canvas.translate(pointerX, pointerY)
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
        }
        previewFrame.addView(pointerOverlay, FrameLayout.LayoutParams(-1, -1))
        mirrorView.setOnTouchListener { view, event -> view.parent?.requestDisallowInterceptTouchEvent(true); handlePreviewTouch(event) }
        // Reserve enough vertical space for the complete laptop keyboard and fixed
        // Start/Stop controls on short portrait screens.
        val previewHeight = if (portraitLayout) {
            minOf(dp(370), (resources.displayMetrics.heightPixels - dp(455)).coerceAtLeast(dp(285)))
        } else {
            minOf(
                resources.displayMetrics.widthPixels - dp(52),
                (resources.displayMetrics.heightPixels - dp(690)).coerceAtLeast(dp(160))
            ).coerceAtLeast(dp(160))
        }
        screenCard.addView(previewFrame, LinearLayout.LayoutParams(-1, previewHeight).apply {
            if (!portraitLayout) topMargin = dp(9)
        })
        content.addView(screenCard, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = if (portraitLayout) dp(5) else dp(9)
        })

        val inputCard = panel().apply {
            if (portraitLayout) {
                setPadding(dp(7), dp(5), dp(7), dp(4))
                setBackgroundColor(Color.rgb(16, 20, 28))
            }
        }
        if (!portraitLayout) inputCard.addView(TextView(this).apply {
            text = "LAPTOP INPUT  •  TOUCHPAD + KEYBOARD"
            setTextColor(Color.rgb(160, 195, 255)); textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        })

        val deck = LaptopDeck(
            this, inputBridge, virtualMouse,
            displayScale = { if (mirrorView.width > 0) mirrorSourceWidth.toFloat() / previewFitScaleWidth() else 1f },
            onCursorChanged = { showMouseCursor() },
            onNotReady = { toast("Mulai Virtual Display terlebih dahulu") }
        )
        // Portrait laptop layout: touchpad directly below preview, keyboard at the bottom.
        // Landscape keeps its existing order and sizing.
        if (portraitLayout) {
            inputCard.addView(deck.buildTouchpad(), LinearLayout.LayoutParams(-1, 0, 1f).apply {
                topMargin = dp(7)
            })
            inputCard.addView(deck.buildKeyboard(), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(10)
            })
        } else {
            inputCard.addView(deck.buildTouchpad(), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
            inputCard.addView(deck.buildKeyboard(), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        if (!portraitLayout) content.addView(inputCard, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(10)
        })
        if (portraitLayout) {
            // Fill the available lower screen area instead of leaving a large blank
            // strip after the touchpad. The touchpad itself expands inside inputCard.
            scroll.addView(content, android.view.ViewGroup.LayoutParams(-1, -1))
            content.addView(inputCard, LinearLayout.LayoutParams(-1, 0, 1f).apply {
                bottomMargin = dp(2)
            })
        } else {
            scroll.addView(content)
            column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        if (portraitLayout) column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // Keep the established landscape controls at the bottom. In portrait,
        // Start/Stop live in the top toolbar beside Settings.
        if (!portraitLayout) {
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            actions.addView(action("MULAI DISPLAY") { startDisplay() }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(5) })
            actions.addView(action("STOP") { stopDisplay() }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(5) })
            column.addView(actions)
        }
        root.addView(column, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(10), dp(9), dp(10), dp(9))
        setBackgroundColor(Color.rgb(22, 29, 42))
    }
    private fun action(label: String, run: () -> Unit) = Button(this).apply {
        text = label; textSize = 11f; setOnClickListener { run() }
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
            val result = runCatching {
                addLog("DISPLAY", "Membuat overlay 720x720/200 dengan dukungan status bar/system decorations")
                val commandResult = ShizukuShell.run("settings put global overlay_display_devices '720x720/200,should_show_system_decorations'")
                addLog("SHELL", "Set overlay display selesai; output=" + commandResult.ifBlank { "(kosong)" })
                Thread.sleep(1200)
                val allExternal = dm.displays.filter { it.displayId != 0 }
                addLog("DISPLAY", "DisplayManager: " + allExternal.joinToString { "id=" + it.displayId + ", name=" + it.name })
                val overlay = allExternal.firstOrNull { it.name.contains("Overlay", true) }
                    ?: allExternal.singleOrNull()
                displayId = overlay?.displayId ?: -1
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
        Thread {
            val result = runCatching {
                val output = ShizukuShell.run("settings put global overlay_display_devices null")
                addLog("SHELL", "Reset overlay_display_devices selesai; output=" + output.ifBlank { "(kosong)" })
                Thread.sleep(450)
                displayId = -1
            }
            runOnUiThread {
                result.onSuccess {
                pendingMirrorDisplayId = -1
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
            fillWidth = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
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
        return if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT)
            maxOf(widthScale, heightScale) else minOf(widthScale, heightScale)
    }

    private fun previewFitScaleWidth(): Float = (mirrorSourceWidth * previewScale()).coerceAtLeast(1f)

    private fun showMouseCursor() {
        if (mirrorView.width <= 0) return
        val scale = previewScale()
        val left = (mirrorView.width - mirrorSourceWidth * scale) / 2f
        val top = (mirrorView.height - mirrorSourceHeight * scale) / 2f
        pointerX = left + virtualMouse.x * scale
        pointerY = top + virtualMouse.y * scale
        if (!pointerVisible) {
            pointerVisible = true
            pointerOverlay.visibility = View.VISIBLE
        }
        pointerOverlay.postInvalidateOnAnimation()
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

    private fun showDiagnosticLog() {
        val logView = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(220, 230, 240))
            setPadding(18, 12, 18, 12)
            setTextIsSelectable(true)
            val appLog = synchronized(diagnosticLog) { diagnosticLog.toString() }
            val serviceLog = getSharedPreferences("diagnostics", MODE_PRIVATE).getString("service_log", "").orEmpty()
            text = (appLog + serviceLog).ifBlank { "Belum ada log diagnosis." }
        }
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
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                synchronized(diagnosticLog) { diagnosticLog.setLength(0) }
                getSharedPreferences("diagnostics", MODE_PRIVATE).edit().remove("service_log").apply()
                addLog("LOG", "Log dibersihkan oleh pengguna")
                logView.text = synchronized(diagnosticLog) { diagnosticLog.toString() }
                toast("Log dihapus")
            }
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
        addLog("STATUS", sh + "; " + overlay + "; Accessibility=" + accessibility + "; displayId=" + displayId)
    }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
