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
    private var displayId = -1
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
    private var uiHosted = false
    private val dm by lazy { getSystemService(DISPLAY_SERVICE) as DisplayManager }
    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { runOnUiThread { addLog("SHIZUKU", "Binder tersambung"); refreshStatus() } }
    private val binderDeadListener = Shizuku.OnBinderDeadListener { runOnUiThread { mirrorUserService = null; addLog("SHIZUKU", "Binder terputus"); refreshStatus() } }
    private var mirrorUserService: IBinder? = null
    private val mirrorServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, DisplayMirrorUserService::class.java))
            .processNameSuffix("display-mirror")
            .tag("display-virtual-wms-mirror")
            .version(2)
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
        root.setPadding(0, systemBarHeight("status_bar_height"), 0, systemBarHeight("navigation_bar_height"))
        val ok = service.showHost(root)
        if (!ok) {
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

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        column.addView(TextView(this).apply {
            text = "DISPLAY VIRTUAL"; textSize = 21f
            setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
        })
        status = TextView(this).apply {
            textSize = 11f; setTextColor(Color.rgb(160, 180, 205))
            setPadding(0, dp(4), 0, dp(8))
        }
        column.addView(status)

        val scroll = ScrollView(this).apply {
            isFillViewport = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val screenCard = panel()
        screenCard.addView(TextView(this).apply {
            text = "VIRTUAL DISPLAY  •  PREVIEW  •  1080 × 1080"
            setTextColor(Color.rgb(160, 195, 255)); textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        })
        val previewFrame = FrameLayout(this).apply { setBackgroundColor(Color.rgb(5, 8, 14)) }
        mirrorView = SurfaceView(this)
        preview = TextView(this).apply {
            text = "Belum ada Virtual Display\nTekan MULAI DISPLAY"
            gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER
            textSize = 15f; setTextColor(Color.LTGRAY)
            setBackgroundColor(Color.TRANSPARENT)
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
        mirrorView.setOnTouchListener { _, event -> handlePreviewTouch(event) }
        val squareSize = (resources.displayMetrics.widthPixels - dp(52)).coerceAtLeast(dp(220))
        screenCard.addView(previewFrame, LinearLayout.LayoutParams(-1, squareSize).apply { topMargin = dp(9) })
        content.addView(screenCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(9) })

        val inputCard = panel()
        inputCard.addView(TextView(this).apply {
            text = "LAPTOP INPUT  •  TOUCHPAD + KEYBOARD"
            setTextColor(Color.rgb(160, 195, 255)); textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        })

        val inputTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dock = TextView(this).apply {
            text = "MINI\nOVERLAY\nDROP HERE"
            gravity = Gravity.CENTER
            textSize = 8f
            setTextColor(Color.rgb(185, 200, 220))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(13, 20, 31))
                setStroke(dp(1), Color.rgb(72, 94, 125))
                cornerRadius = dp(7).toFloat()
            }
            addOnLayoutChangeListener(View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
                val location = IntArray(2)
                view.getLocationOnScreen(location)
                getSharedPreferences("display_ui", MODE_PRIVATE).edit()
                    .putInt("dock_left", location[0]).putInt("dock_top", location[1])
                    .putInt("dock_right", location[0] + view.width).putInt("dock_bottom", location[1] + view.height)
                    .apply()
            })
        }
        val pad = TextView(this).apply {
            text = "TOUCHPAD\n\nGeser = pointer   •   Ketuk = klik"
            gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER
            textSize = 11f; setTextColor(Color.rgb(205, 215, 230))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(28, 36, 50))
                setStroke(dp(1), Color.rgb(65, 82, 108))
                cornerRadius = dp(9).toFloat()
            }
            setOnTouchListener { view, event ->
                val id = displayId
                val usable = id >= 0 && ShizukuShell.granted() && mirrorView.width > 0 && mirrorView.height > 0
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x; downY = event.y
                        padStartX = event.x; padStartY = event.y
                        if (!pointerVisible) {
                            pointerX = mirrorView.width / 2f
                            pointerY = mirrorView.height / 2f
                        }
                        pointerVisible = true
                        pointerOverlay.visibility = View.VISIBLE
                        pointerOverlay.invalidate()
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (usable) {
                            val scale = 1.65f
                            pointerX = (pointerX + (event.x - downX) * scale)
                                .coerceIn(1f, (mirrorView.width - dp(22)).coerceAtLeast(1).toFloat())
                            pointerY = (pointerY + (event.y - downY) * scale)
                                .coerceIn(1f, (mirrorView.height - dp(32)).coerceAtLeast(1).toFloat())
                            pointerOverlay.invalidate()
                        }
                        downX = event.x; downY = event.y
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val moved = kotlin.math.hypot(
                            (event.x - padStartX).toDouble(),
                            (event.y - padStartY).toDouble()
                        ) > dp(8)
                        if (usable && !moved) {
                            val point = previewToDisplay(pointerX, pointerY)
                            Thread {
                                runCatching {
                                    ShizukuShell.run("input -d $id tap " + point.first + " " + point.second)
                                    addLog("TOUCHPAD", "Tap klik display=" + id + " at=" + point.first + "," + point.second)
                                }.onFailure { addLog("TOUCHPAD_ERROR", it.toString()) }
                            }.start()
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> true
                    else -> true
                }
            }
        }
        inputTop.addView(pad, LinearLayout.LayoutParams(0, dp(92), 1f).apply { marginEnd = dp(7) })
        inputTop.addView(dock, LinearLayout.LayoutParams(dp(92), dp(92)))
        inputCard.addView(inputTop, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })

        val keyboard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(7), 0, 0)
        }
        keyboard.addView(keyRow("1234567890", 0))
        keyboard.addView(keyRow("QWERTYUIOP", 0))
        keyboard.addView(keyRow("ASDFGHJKL", 0))
        val bottomLetters = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bottomLetters.addView(keyButton("⇧", 59), LinearLayout.LayoutParams(0, dp(38), 1.25f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
        "ZXCVBNM".forEach { ch ->
            bottomLetters.addView(keyButton(ch.toString(), letterKeyCode(ch)), LinearLayout.LayoutParams(0, dp(38), 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
        }
        bottomLetters.addView(keyButton("⌫", 67), LinearLayout.LayoutParams(0, dp(38), 1.25f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
        keyboard.addView(bottomLetters)
        val special = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        special.addView(keyButton("?123", 63), LinearLayout.LayoutParams(0, dp(40), 1.2f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
        special.addView(keyButton(",", 55), LinearLayout.LayoutParams(0, dp(40), .8f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
        special.addView(keyButton("SPACE", 62), LinearLayout.LayoutParams(0, dp(40), 4f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
        special.addView(keyButton(".", 56), LinearLayout.LayoutParams(0, dp(40), .8f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
        special.addView(keyButton("↵", 66), LinearLayout.LayoutParams(0, dp(40), 1.2f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
        keyboard.addView(special)
        inputCard.addView(keyboard)
        content.addView(inputCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        scroll.addView(content)
        column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        actions.addView(action("MULAI DISPLAY") { startDisplay() }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(5) })
        actions.addView(action("STOP") { stopDisplay() }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginStart = dp(5) })
        column.addView(actions)
        root.addView(column, FrameLayout.LayoutParams(-1, -1))

        val fab = TextView(this).apply {
            text = "⚙"; textSize = 23f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); setBackgroundColor(Color.rgb(48, 92, 160)); elevation = dp(12).toFloat()
            setOnClickListener { showSettings() }
        }
        val fabSize = dp(48)
        root.addView(fab, FrameLayout.LayoutParams(fabSize, fabSize, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(22), dp(66))
        })
        setContentView(root)
    }

    private fun keyRow(keys: String, unused: Int): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        keys.forEach { ch ->
            val code = if (ch in '0'..'9') 7 + (ch - '0') else letterKeyCode(ch)
            row.addView(keyButton(ch.toString(), code), LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            })
        }
        return row
    }

    private fun letterKeyCode(ch: Char): Int = when (ch.uppercaseChar()) {
        'A' -> 29; 'B' -> 30; 'C' -> 31; 'D' -> 32; 'E' -> 33; 'F' -> 34
        'G' -> 35; 'H' -> 36; 'I' -> 37; 'J' -> 38; 'K' -> 39; 'L' -> 40
        'M' -> 41; 'N' -> 42; 'O' -> 43; 'P' -> 44; 'Q' -> 45; 'R' -> 46
        'S' -> 47; 'T' -> 48; 'U' -> 49; 'V' -> 50; 'W' -> 51; 'X' -> 52
        'Y' -> 53; 'Z' -> 54; else -> 0
    }

    private fun keyButton(label: String, keyCode: Int): TextView {
        val density = resources.displayMetrics.density
        val view = TextView(this).apply {
            text = label; gravity = Gravity.CENTER; textSize = if (label.length > 1) 10f else 13f
            setTextColor(Color.rgb(235, 240, 248))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(39, 50, 68))
                setStroke((density).toInt().coerceAtLeast(1), Color.rgb(68, 84, 108))
                cornerRadius = 6 * density
            }
            elevation = density
            setOnClickListener {
                val id = displayId
                if (id < 0 || !ShizukuShell.granted()) {
                    toast("Mulai Virtual Display terlebih dahulu")
                    return@setOnClickListener
                }
                Thread {
                    runCatching { ShizukuShell.run("input -d $id keyevent $keyCode") }
                        .onSuccess { addLog("KEYBOARD", "$label -> keyCode=$keyCode display=$id") }
                        .onFailure { addLog("KEYBOARD_ERROR", it.toString()) }
                }.start()
            }
        }
        return view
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
                addLog("DISPLAY", "Mengirim perintah membuat overlay 1080x1080/240")
                val commandResult = ShizukuShell.run("settings put global overlay_display_devices '1080x1080/240'")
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
                    preview.text = if (id >= 0) "Mencoba mirror Display ID: $id…" else "Perintah terkirim, tetapi display belum terdeteksi. Periksa dukungan ROM."
                    if (id >= 0) {
                        pendingMirrorDisplayId = id
                        hostUiInOverlay()
                        mirrorView.post { if (mirrorView.holder.surface.isValid) attachPendingMirror(id) }
                    }
                    refreshStatus()
                }.onFailure { preview.text = it.message ?: "Gagal membuat display"; refreshStatus() }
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
                displayId = -1
            }
            runOnUiThread {
                result.onSuccess {
                pendingMirrorDisplayId = -1
                mirrorController.release()
                returnUiToActivity()
                preview.text = "Virtual Display dihentikan"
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
            preview.text = "Display aktif (ID $id)\nMenunggu Shizuku UserService…"
            addLog("MIRROR_WAIT", "Display=$id menunggu binder UserService")
            return
        }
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
        val attached = mirrorController.attach(id, mirrorView, service, metrics.widthPixels, metrics.heightPixels)
        if (attached) { preview.visibility = View.GONE; addLog("PREVIEW_INPUT", "Preview siap menerima tap/drag; cursor overlay aktif") } else preview.visibility = View.VISIBLE
        preview.text = if (attached) "" else "Display aktif (ID $id)\nMirror gagal. Buka Log Diagnosis."
    }

    private fun handlePreviewTouch(event: MotionEvent): Boolean {
        val id = displayId
        if (id < 0 || !ShizukuShell.granted()) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                previewDownX = event.x
                previewDownY = event.y
                touchDownTime = event.downTime
                pointerX = event.x.coerceIn(1f, (mirrorView.width - dp(22)).coerceAtLeast(1).toFloat())
                pointerY = event.y.coerceIn(1f, (mirrorView.height - dp(32)).coerceAtLeast(1).toFloat())
                pointerVisible = true
                pointerOverlay.visibility = View.VISIBLE
                pointerOverlay.invalidate()
                injectDirectTouch(MotionEvent.ACTION_DOWN, event.x, event.y, event.downTime, event.eventTime)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                pointerX = event.x.coerceIn(1f, (mirrorView.width - dp(22)).coerceAtLeast(1).toFloat())
                pointerY = event.y.coerceIn(1f, (mirrorView.height - dp(32)).coerceAtLeast(1).toFloat())
                pointerOverlay.invalidate()
                injectDirectTouch(MotionEvent.ACTION_MOVE, event.x, event.y, event.downTime, event.eventTime)
                return true
            }
            MotionEvent.ACTION_UP -> {
                pointerX = event.x
                pointerY = event.y
                pointerOverlay.invalidate()
                injectDirectTouch(MotionEvent.ACTION_UP, event.x, event.y, event.downTime, event.eventTime)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                injectDirectTouch(MotionEvent.ACTION_CANCEL, event.x, event.y, event.downTime, event.eventTime)
                return true
            }
        }
        return true
    }

    private fun injectDirectTouch(action: Int, x: Float, y: Float, downTime: Long, eventTime: Long) {
        val id = displayId
        if (id < 0) return
        val point = previewToDisplay(x, y)
        touchInputExecutor.execute {
            runCatching {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken("com.kerenpandi.displayvirtual.IDisplayMirrorUserService")
                    data.writeInt(id)
                    data.writeLong(downTime)
                    data.writeLong(eventTime)
                    data.writeInt(action)
                    data.writeFloat(point.first.toFloat())
                    data.writeFloat(point.second.toFloat())
                    if (!mirrorUserService!!.transact(2, data, reply, 0)) {
                        error("UserService menolak event sentuhan")
                    }
                    reply.readException()
                    if (reply.readInt() != 1) error(reply.readString() ?: "InputManager gagal menerima sentuhan")
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            }.onFailure { addLog("DIRECT_TOUCH_ERROR", android.util.Log.getStackTraceString(it)) }
        }
    }

    private fun previewToDisplay(x: Float, y: Float): Pair<Int, Int> {
        val scale = minOf(mirrorView.width.toFloat() / mirrorSourceWidth, mirrorView.height.toFloat() / mirrorSourceHeight)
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
