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
    private val diagnosticLog = StringBuilder()
    private lateinit var status: TextView
    private lateinit var preview: TextView
    private lateinit var mirrorView: SurfaceView
    private lateinit var mirrorController: DisplayMirrorController
    private lateinit var root: FrameLayout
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
    }

    override fun onDestroy() {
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
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(18, 14, 18, 18) }
        column.addView(TextView(this).apply { text = "DISPLAY VIRTUAL"; textSize = 21f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD })
        status = TextView(this).apply { textSize = 12f; setTextColor(Color.rgb(160, 180, 205)); setPadding(0, 6, 0, 12) }
        column.addView(status)
        val screenCard = panel()
        screenCard.addView(TextView(this).apply { text = "VIRTUAL DISPLAY  •  PREVIEW"; setTextColor(Color.rgb(160, 195, 255)); textSize = 11f; typeface = Typeface.DEFAULT_BOLD })
        val previewFrame = FrameLayout(this).apply { setBackgroundColor(Color.rgb(5, 8, 14)) }
        mirrorView = SurfaceView(this)
        preview = TextView(this).apply {
            text = "Belum ada Virtual Display\\nTekan MULAI DISPLAY"
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            textSize = 17f
            setTextColor(Color.LTGRAY)
            setBackgroundColor(Color.TRANSPARENT)
        }
        previewFrame.addView(mirrorView, FrameLayout.LayoutParams(-1, -1))
        previewFrame.addView(preview, FrameLayout.LayoutParams(-1, -1))
        screenCard.addView(previewFrame, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = 10 })
        column.addView(screenCard, LinearLayout.LayoutParams(-1, 0, 5f).apply { bottomMargin = 12 })

        val trackCard = panel()
        trackCard.addView(TextView(this).apply { text = "LAPTOP TRACKPAD"; setTextColor(Color.rgb(160,195,255)); textSize = 11f; typeface = Typeface.DEFAULT_BOLD })
        val pad = TextView(this).apply {
            text = "AREA TRACKPAD\nGeser untuk menggerakkan pointer • Ketuk untuk klik"
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            textSize = 13f
            setTextColor(Color.rgb(205,215,230))
            setBackgroundColor(Color.rgb(28,36,50))
            setOnTouchListener { view, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> { downX = event.x; downY = event.y; true }
                    MotionEvent.ACTION_UP -> {
                        val dx = event.x - downX; val dy = event.y - downY
                        val id = displayId
                        if (id >= 0 && ShizukuShell.granted()) {
                            val w = 720; val h = 1280
                            val padWidth = (view.width.takeIf { it > 0 } ?: w).toFloat()
                            val padHeight = (view.height.takeIf { it > 0 } ?: h).toFloat()
                            val x1 = (downX / padWidth * w).toInt().coerceIn(0, w - 1)
                            val y1 = (downY / padHeight * h).toInt().coerceIn(0, h - 1)
                            val x2 = (x1 + dx / padWidth * w).toInt().coerceIn(0, w - 1)
                            val y2 = (y1 + dy / padHeight * h).toInt().coerceIn(0, h - 1)
                            addLog("TRACKPAD", "Input display=$id; from=$x1,$y1 to=$x2,$y2")
                            Thread { runCatching { if (kotlin.math.abs(dx) + kotlin.math.abs(dy) < 12) ShizukuShell.run("input -d $id tap $x1 $y1") else ShizukuShell.run("input -d $id swipe $x1 $y1 $x2 $y2 180") } }.start()
                        }
                        true
                    }
                    else -> true
                }
            }
        }
        trackCard.addView(pad, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = 10 })
        column.addView(trackCard, LinearLayout.LayoutParams(-1, 0, 3f).apply { bottomMargin = 12 })

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        actions.addView(action("MULAI DISPLAY") { startDisplay() }, LinearLayout.LayoutParams(0, 52, 1f).apply { marginEnd = 6 })
        actions.addView(action("STOP") { stopDisplay() }, LinearLayout.LayoutParams(0, 52, 1f).apply { marginStart = 6 })
        column.addView(actions)
        root.addView(column, FrameLayout.LayoutParams(-1, -1))
        val fab = TextView(this).apply {
            text = "⚙"; textSize = 24f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); setBackgroundColor(Color.rgb(48, 92, 160)); elevation = 12f
            setOnClickListener { showSettings() }
        }
        val fabSize = (56 * resources.displayMetrics.density).toInt()
        root.addView(fab, FrameLayout.LayoutParams(fabSize, fabSize, Gravity.BOTTOM or Gravity.END).apply { setMargins(0,0,26,94) })
        setContentView(root)
    }

    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(14, 12, 14, 12); setBackgroundColor(Color.rgb(22, 29, 42))
    }
    private fun action(label: String, run: () -> Unit) = Button(this).apply { text = label; textSize = 12f; setOnClickListener { run() } }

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
                addLog("DISPLAY", "Mengirim perintah membuat overlay 720x1280/240")
                val commandResult = ShizukuShell.run("settings put global overlay_display_devices '720x1280/240'")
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
        val items = arrayOf("Izin Shizuku / ADB", "Izin tampil di atas aplikasi (Overlay)", "Aktifkan Accessibility", "Refresh status izin", "Log diagnosis • salin / hapus")
        android.app.AlertDialog.Builder(this).setTitle("Pengaturan & Perizinan").setItems(items) { _, which ->
            when (which) {
                0 -> if (Shizuku.pingBinder()) { if (!ShizukuShell.granted()) Shizuku.requestPermission(requestCode) else toast("Shizuku sudah diizinkan") } else toast("Buka aplikasi Shizuku dan mulai service")
                1 -> startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                2 -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                3 -> refreshStatus()
                4 -> showDiagnosticLog()
            }
        }.setNegativeButton("Tutup", null).show()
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
            preview.text = "Display aktif (ID $id)\\nMenunggu Shizuku UserService…"
            addLog("MIRROR_WAIT", "Display=$id menunggu binder UserService")
            return
        }
        val attached = mirrorController.attach(id, mirrorView, service)
        preview.text = if (attached) "" else "Display aktif (ID $id)\\nMirror gagal. Buka Log Diagnosis."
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
