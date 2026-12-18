package com.kerenpandi.displayvirtual

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot

/**
 * "Graphite" laptop deck: control row (Back/Home/Recent/Asisten/Scroll 4 arah/Keluar),
 * a precision touchpad with left/right click zones and a full laptop keyboard.
 * Everything is injected through [InputBridge] in real time.
 */
class LaptopDeck(
    private val context: Context,
    private val bridge: InputBridge,
    private val mouse: VirtualMouse,
    /** display px per touchpad px (roughly display width / preview width) */
    private val displayScale: () -> Float,
    private val onCursorChanged: () -> Unit,
    private val onNotReady: () -> Unit,
    private val onAssistant: () -> Unit = {},
    private val onExit: () -> Unit = {}
) {
    private val density = context.resources.displayMetrics.density
    private val portraitLayout = context.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
    private fun dp(v: Float) = v * density
    private fun dpi(v: Int) = (v * density).toInt()
    private val handler = Handler(Looper.getMainLooper())

    companion object {
        // ---- Graphite palette ----
        val BG = Color.rgb(13, 17, 28)
        val PANEL = Color.rgb(24, 29, 42)
        val STROKE = Color.rgb(44, 51, 68)
        val KEY = Color.rgb(38, 44, 58)
        val KEY_PRESSED = Color.rgb(66, 76, 98)
        val MOD = Color.rgb(29, 34, 47)
        val ACCENT = Color.rgb(59, 130, 246)
        val DANGER_BG = Color.rgb(74, 30, 36)
        val DANGER = Color.rgb(248, 113, 113)
        val TEXT = Color.rgb(232, 236, 244)
        val TEXT_DIM = Color.rgb(150, 160, 180)
        val SHADOW = Color.rgb(7, 9, 15)
    }

    // ---- Keyboard state ----
    private var shift = 0 // 0 off, 1 one-shot, 2 caps lock
    private var lastShiftTap = 0L
    private var ctrl = false
    private var alt = false
    private var symbols = false
    private lateinit var keyboardBox: LinearLayout
    private val modifierViews = ArrayList<Pair<String, TextView>>()
    private val repeatable = setOf(KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_SPACE,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN)

    // ------------------------------------------------------------------ control row

    fun buildControlRow(): View {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        fun add(icon: Int, label: String, danger: Boolean = false, touch: View.OnTouchListener) {
            row.addView(ControlButton(icon, label, danger).apply { setOnTouchListener(touch) },
                LinearLayout.LayoutParams(0, dpi(if (portraitLayout) 46 else 40), 1f).apply {
                    setMargins(dpi(2), 0, dpi(2), 0)
                })
        }
        add(ICON_BACK, "Back", touch = systemKey(KeyEvent.KEYCODE_BACK))
        add(ICON_HOME, "Home", touch = systemKey(KeyEvent.KEYCODE_HOME))
        add(ICON_RECENT, "Recent", touch = systemKey(KeyEvent.KEYCODE_APP_SWITCH))
        add(ICON_ASSIST, "Asisten", touch = tapAction { onAssistant() })
        add(ICON_SCROLL_L, "Kiri", touch = scrollRepeat(0f, -1f))
        add(ICON_SCROLL_R, "Kanan", touch = scrollRepeat(0f, 1f))
        add(ICON_SCROLL_U, "Atas", touch = scrollRepeat(1f, 0f))
        add(ICON_SCROLL_D, "Bawah", touch = scrollRepeat(-1f, 0f))
        add(ICON_POWER, "Keluar", danger = true, touch = tapAction { onExit() })
        return row
    }

    /** Sends a navigation key to the virtual display only. */
    private fun systemKey(code: Int) = View.OnTouchListener { v, e ->
        v.parent?.requestDisallowInterceptTouchEvent(true)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                v.isPressed = true
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (!bridge.ready) onNotReady() else bridge.pressKey(code)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.isPressed = false
        }
        true
    }

    private fun tapAction(run: () -> Unit) = View.OnTouchListener { v, e ->
        v.parent?.requestDisallowInterceptTouchEvent(true)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { v.isPressed = true; v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }
            MotionEvent.ACTION_UP -> { v.isPressed = false; handler.post(run) }
            MotionEvent.ACTION_CANCEL -> v.isPressed = false
        }
        true
    }

    /** Hold to keep scrolling (vertical = up/down wheel, horizontal = left/right) at the cursor. */
    private fun scrollRepeat(vertical: Float, horizontal: Float): View.OnTouchListener {
        val tick = object : Runnable {
            override fun run() { mouse.scroll(vertical, horizontal); handler.postDelayed(this, 70) }
        }
        return View.OnTouchListener { v, e ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    if (!bridge.ready) onNotReady() else { mouse.scroll(vertical, horizontal); handler.postDelayed(tick, 320) }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; handler.removeCallbacks(tick) }
            }
            true
        }
    }

    private val ICON_BACK = 0
    private val ICON_HOME = 1
    private val ICON_RECENT = 2
    private val ICON_ASSIST = 3
    private val ICON_SCROLL_L = 4
    private val ICON_SCROLL_R = 5
    private val ICON_POWER = 6
    private val ICON_SCROLL_U = 7
    private val ICON_SCROLL_D = 8

    private inner class ControlButton(private val icon: Int, private val label: String, private val danger: Boolean) : View(context) {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = dp(1.8f); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
            color = if (danger) DANGER else TEXT
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = if (danger) DANGER else TEXT }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(10f); textAlign = Paint.Align.CENTER; color = if (danger) Color.rgb(230, 140, 140) else TEXT_DIM
        }
        private val path = Path()
        private val rect = RectF()

        init {
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply {
                    cornerRadius = dp(12f); setColor(if (danger) Color.rgb(110, 40, 48) else KEY_PRESSED)
                })
                addState(intArrayOf(), GradientDrawable().apply {
                    cornerRadius = dp(12f); setColor(if (danger) DANGER_BG else PANEL); setStroke(dpi(1), if (danger) Color.rgb(110, 45, 52) else STROKE)
                })
            }
            contentDescription = label
        }

        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            val showLabel = height > dp(38f)
            val cx = width / 2f
            val cy = if (showLabel) height * 0.38f else height / 2f
            val s = dp(7f)
            path.reset()
            when (icon) {
                ICON_BACK -> { path.moveTo(cx + s * .35f, cy - s * .8f); path.lineTo(cx - s * .45f, cy); path.lineTo(cx + s * .35f, cy + s * .8f); c.drawPath(path, stroke) }
                ICON_HOME -> c.drawCircle(cx, cy, s * .8f, stroke)
                ICON_RECENT -> { rect.set(cx - s, cy - s * .6f, cx + s, cy + s * .6f); c.drawRoundRect(rect, dp(2f), dp(2f), stroke) }
                ICON_ASSIST -> {
                    path.moveTo(cx, cy - s); path.quadTo(cx, cy, cx + s, cy); path.quadTo(cx, cy, cx, cy + s)
                    path.quadTo(cx, cy, cx - s, cy); path.quadTo(cx, cy, cx, cy - s); c.drawPath(path, fill)
                }
                ICON_SCROLL_L, ICON_SCROLL_R -> {
                    val d = if (icon == ICON_SCROLL_L) -1f else 1f
                    c.drawLine(cx - s * d, cy, cx + s * .4f * d, cy, stroke)
                    path.moveTo(cx - s * .4f * d, cy - s * .5f); path.lineTo(cx - s * d, cy); path.lineTo(cx - s * .4f * d, cy + s * .5f)
                    c.drawPath(path, stroke)
                    c.drawCircle(cx + s * .75f * d, cy, dp(1.2f), fill)
                }
                ICON_SCROLL_U, ICON_SCROLL_D -> {
                    val d = if (icon == ICON_SCROLL_U) -1f else 1f
                    c.drawLine(cx, cy - s * d, cx, cy + s * .4f * d, stroke)
                    path.moveTo(cx - s * .5f, cy - s * .4f * d); path.lineTo(cx, cy - s * d); path.lineTo(cx + s * .5f, cy - s * .4f * d)
                    c.drawPath(path, stroke)
                    c.drawCircle(cx, cy + s * .75f * d, dp(1.2f), fill)
                }
                ICON_POWER -> {
                    rect.set(cx - s * .85f, cy - s * .85f, cx + s * .85f, cy + s * .85f)
                    c.drawArc(rect, -60f, 300f, false, stroke)
                    c.drawLine(cx, cy - s * 1.05f, cx, cy - s * .1f, stroke)
                }
            }
            if (showLabel) c.drawText(label, cx, height - dp(7f), text)
        }
    }

    // ------------------------------------------------------------------ touchpad

    /** Attach mouse gestures directly to the mirrored desktop surface. */
    fun bindMouseGestures(surface: View) {
        surface.setOnTouchListener(TouchpadGestures())
    }

    fun buildTouchpad(): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(18f); setColor(PANEL); setStroke(dpi(1), STROKE) }
            clipToOutline = true
        }
        val pad = TextView(context).apply {
            text = "Touchpad · 1 jari gerak · 2 jari scroll · 3 jari Recent"
            gravity = Gravity.CENTER
            textSize = 11f
            setTextColor(Color.argb(110, 200, 210, 230))
            setOnTouchListener(TouchpadGestures())
        }
        box.addView(pad, LinearLayout.LayoutParams(-1, if (portraitLayout) 0 else dpi(96), if (portraitLayout) 1f else 0f))
        box.addView(View(context).apply { setBackgroundColor(STROKE) }, LinearLayout.LayoutParams(-1, dpi(1)))
        val buttons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(mouseButton("Klik kiri", MotionEvent.BUTTON_PRIMARY), LinearLayout.LayoutParams(0, dpi(38), 1f))
        buttons.addView(View(context).apply { setBackgroundColor(STROKE) }, LinearLayout.LayoutParams(dpi(1), -1))
        buttons.addView(mouseButton("Klik kanan", MotionEvent.BUTTON_SECONDARY), LinearLayout.LayoutParams(0, dpi(38), 1f))
        box.addView(buttons, LinearLayout.LayoutParams(-1, dpi(38)))
        return box
    }

    private fun mouseButton(label: String, button: Int): View = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = 12f
        setTextColor(TEXT_DIM)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), GradientDrawable().apply { setColor(KEY_PRESSED) })
            addState(intArrayOf(), GradientDrawable().apply { setColor(Color.TRANSPARENT) })
        }
        setOnTouchListener { v, e ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            if (!bridge.ready) { if (e.actionMasked == MotionEvent.ACTION_DOWN) onNotReady(); return@setOnTouchListener true }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.isPressed = true; v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); mouse.press(button); onCursorChanged() }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; mouse.release(button) }
            }
            true
        }
    }

    /** Laptop touchpad: pointer acceleration, tap-to-click, 2-finger scroll / right-click, tap-tap-drag, 3-finger Recent. */
    private inner class TouchpadGestures : View.OnTouchListener {
        private var lastX = 0f
        private var lastY = 0f
        private var lastTime = 0L
        private var startX = 0f
        private var startY = 0f
        private var downAt = 0L
        private var maxPointers = 1
        private var moved = false
        private var lastTapUp = 0L
        private var dragging = false
        private var scrollV = 0f
        private var scrollH = 0f
        private var remX = 0f
        private var remY = 0f
        private val slop = dp(6f)

        private fun centroid(e: MotionEvent, skip: Int = -1): Pair<Float, Float> {
            var sx = 0f; var sy = 0f; var n = 0
            for (i in 0 until e.pointerCount) {
                if (i == skip) continue
                sx += e.getX(i); sy += e.getY(i); n++
            }
            return if (n == 0) e.x to e.y else (sx / n) to (sy / n)
        }

        private fun movePointer(x: Float, y: Float, t: Long) {
            val dx = x - lastX; val dy = y - lastY
            val dt = (t - lastTime).coerceAtLeast(1L)
            lastX = x; lastY = y; lastTime = t
            if (!moved && hypot(x - startX, y - startY) > slop) moved = true
            if (dx == 0f && dy == 0f) return
            // Smooth acceleration curve: slow = precise, fast = covers the whole screen.
            val speed = hypot(dx, dy) / density / dt // dp per ms
            val accel = 0.9f + 2.4f * ((speed - 0.05f) / 1.2f).coerceIn(0f, 1f)
            val gain = accel * displayScale()
            remX += dx * gain; remY += dy * gain
            mouse.moveBy(remX, remY)
            remX = 0f; remY = 0f
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            v.parent?.requestDisallowInterceptTouchEvent(true)
            if (!bridge.ready) {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) onNotReady()
                return true
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = e.x; lastY = e.y; startX = e.x; startY = e.y
                    lastTime = e.eventTime; downAt = e.eventTime
                    maxPointers = 1; moved = false; scrollV = 0f; scrollH = 0f
                    if (e.eventTime - lastTapUp < 260) {
                        dragging = true
                        mouse.press(MotionEvent.BUTTON_PRIMARY)
                    }
                    onCursorChanged()
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    maxPointers = maxOf(maxPointers, e.pointerCount)
                    val (cx, cy) = centroid(e)
                    lastX = cx; lastY = cy; startX = cx; startY = cy
                }
                MotionEvent.ACTION_MOVE -> {
                    if (e.pointerCount >= 3) {
                        val (cx, cy) = centroid(e)
                        if (hypot(cx - startX, cy - startY) > slop) moved = true
                    } else if (e.pointerCount == 2) {
                        val (cx, cy) = centroid(e)
                        val dx = cx - lastX; val dy = cy - lastY
                        lastX = cx; lastY = cy
                        if (hypot(cx - startX, cy - startY) > slop) moved = true
                        if (moved && !dragging) {
                            // natural scrolling, like a laptop touchpad
                            scrollV += dy / dp(26f)
                            scrollH -= dx / dp(26f)
                            if (abs(scrollV) >= 0.04f || abs(scrollH) >= 0.04f) {
                                mouse.scroll(scrollV, scrollH)
                                scrollV = 0f; scrollH = 0f
                            }
                        }
                    } else {
                        // Use batched history so fast swipes stay precise between frames.
                        for (h in 0 until e.historySize) movePointer(e.getHistoricalX(h), e.getHistoricalY(h), e.getHistoricalEventTime(h))
                        movePointer(e.x, e.y, e.eventTime)
                        mouse.flush()
                        onCursorChanged()
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val (cx, cy) = centroid(e, skip = e.actionIndex)
                    lastX = cx; lastY = cy; lastTime = e.eventTime
                }
                MotionEvent.ACTION_UP -> {
                    val duration = e.eventTime - downAt
                    when {
                        dragging -> {
                            mouse.release(MotionEvent.BUTTON_PRIMARY)
                            dragging = false; lastTapUp = 0L
                        }
                        maxPointers >= 3 -> {
                            bridge.pressKey(KeyEvent.KEYCODE_APP_SWITCH); lastTapUp = 0L
                            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        }
                        !moved && duration < 230 && maxPointers == 2 -> {
                            mouse.click(MotionEvent.BUTTON_SECONDARY); lastTapUp = 0L
                            v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                        }
                        !moved && duration < 230 -> {
                            mouse.click(MotionEvent.BUTTON_PRIMARY); lastTapUp = e.eventTime
                        }
                        else -> lastTapUp = 0L
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) { mouse.release(MotionEvent.BUTTON_PRIMARY); dragging = false }
                }
            }
            return true
        }
    }

    // ------------------------------------------------------------------ keyboard

    fun buildKeyboard(): View {
        keyboardBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(5), dpi(7), dpi(5), dpi(7))
            background = GradientDrawable().apply { setColor(Color.rgb(17, 21, 33)); cornerRadius = dp(20f); setStroke(dpi(1), STROKE) }
        }
        renderKeyboard()
        return keyboardBox
    }

    private data class Key(
        val label: String,
        val code: Int = 0,
        val char: Char? = null,
        val weight: Float = 1f,
        val modifier: Boolean = false,
        val small: Boolean = false,
        val action: (() -> Unit)? = null
    )

    private fun letter(c: Char) = Key(c.uppercaseChar().toString(), KeyEvent.keyCodeFromString("KEYCODE_" + c.uppercaseChar()))
    private fun fn(label: String, code: Int) = Key(label, code, modifier = true, small = true)

    private fun renderKeyboard() {
        keyboardBox.removeAllViews()
        modifierViews.clear()
        val rows = ArrayList<List<Key>>()
        if (!symbols) {
            rows += listOf(fn("Esc", KeyEvent.KEYCODE_ESCAPE)) +
                (1..8).map { fn("F$it", KeyEvent.KEYCODE_F1 + it - 1) } + listOf(fn("Del", KeyEvent.KEYCODE_FORWARD_DEL))
            rows += "1234567890".map { Key(it.toString(), KeyEvent.KEYCODE_0 + (it - '0')) }
            rows += "qwertyuiop".map(::letter)
            rows += listOf(Key("Tab", KeyEvent.KEYCODE_TAB, weight = 1.2f, modifier = true)) + "asdfghjkl".map(::letter) +
                listOf(Key("⌫", KeyEvent.KEYCODE_DEL, weight = 1.3f, modifier = true))
            rows += listOf(Key("⇧", weight = 1.6f, modifier = true) { toggleShift() }) +
                "zxcvbnm".map(::letter) +
                listOf(Key("↵", KeyEvent.KEYCODE_ENTER, weight = 1.6f, modifier = true))
        } else {
            rows += listOf(fn("Esc", KeyEvent.KEYCODE_ESCAPE)) +
                (9..12).map { fn("F$it", KeyEvent.KEYCODE_F1 + it - 1) } +
                listOf(fn("Home", KeyEvent.KEYCODE_MOVE_HOME), fn("End", KeyEvent.KEYCODE_MOVE_END),
                    fn("PgUp", KeyEvent.KEYCODE_PAGE_UP), fn("PgDn", KeyEvent.KEYCODE_PAGE_DOWN), fn("Del", KeyEvent.KEYCODE_FORWARD_DEL))
            rows += "!@#$%^&*()".map { Key(it.toString(), char = it) }
            rows += "-_=+[]{}\\|".map { Key(it.toString(), char = it) }
            rows += listOf(Key("Tab", KeyEvent.KEYCODE_TAB, weight = 1.2f, modifier = true)) +
                ";:'\"/?<>".map { Key(it.toString(), char = it) } +
                listOf(Key("⌫", KeyEvent.KEYCODE_DEL, weight = 1.3f, modifier = true))
            rows += listOf(Key("⇧", weight = 1.6f, modifier = true) { toggleShift() }) +
                "`~,.".map { Key(it.toString(), char = it) } +
                listOf(Key("Ins", KeyEvent.KEYCODE_INSERT, modifier = true), Key("Menu", KeyEvent.KEYCODE_MENU, modifier = true)) +
                listOf(Key("↵", KeyEvent.KEYCODE_ENTER, weight = 1.6f, modifier = true))
        }
        val bottom = listOf(
            Key("Ctrl", weight = 1.2f, modifier = true) { ctrl = !ctrl; refreshModifiers() },
            Key("Alt", weight = 1.05f, modifier = true) { alt = !alt; refreshModifiers() },
            Key(if (symbols) "ABC" else "123", weight = 1.05f, modifier = true) { symbols = !symbols; renderKeyboard() },
            Key("spasi", KeyEvent.KEYCODE_SPACE, weight = 3.3f)
        )
        val keyH = if (portraitLayout) 46 else 34
        val smallH = if (portraitLayout) 34 else 28
        rows.forEach { row -> keyboardBox.addView(rowView(row, if (row.first().small) smallH else keyH)) }
        // Bottom row with ◀ ▲▼ ▶ arrow cluster.
        val last = rowView(bottom, keyH)
        fun arrowLp() = LinearLayout.LayoutParams(0, dpi(keyH), 0.9f).apply { setMargins(dpi(2), dpi(2), dpi(2), dpi(2)) }
        last.addView(keyView(Key("◀", KeyEvent.KEYCODE_DPAD_LEFT, modifier = true)), arrowLp())
        val upDown = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        upDown.addView(keyView(Key("▲", KeyEvent.KEYCODE_DPAD_UP, modifier = true, small = true)), LinearLayout.LayoutParams(-1, 0, 1f).apply { bottomMargin = dpi(1) })
        upDown.addView(keyView(Key("▼", KeyEvent.KEYCODE_DPAD_DOWN, modifier = true, small = true)), LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dpi(1) })
        last.addView(upDown, arrowLp())
        last.addView(keyView(Key("▶", KeyEvent.KEYCODE_DPAD_RIGHT, modifier = true)), arrowLp())
        keyboardBox.addView(last)
        refreshModifiers()
    }

    private fun rowView(row: List<Key>, height: Int): LinearLayout {
        val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        row.forEach { key ->
            val lp = LinearLayout.LayoutParams(0, dpi(height), key.weight).apply { setMargins(dpi(2), dpi(2), dpi(2), dpi(2)) }
            line.addView(keyView(key), lp)
        }
        return line
    }

    private fun keyBackground(face: Int, pressed: Int): StateListDrawable {
        fun layer(color: Int): LayerDrawable {
            val shadow = GradientDrawable().apply { setColor(SHADOW); cornerRadius = dp(9f) }
            val top = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(lighten(color, 10), color)).apply { cornerRadius = dp(9f) }
            return LayerDrawable(arrayOf(shadow, top)).apply { setLayerInset(1, 0, 0, 0, dpi(2)) }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), layer(pressed))
            addState(intArrayOf(), layer(face))
        }
    }

    private fun lighten(c: Int, by: Int) = Color.rgb((Color.red(c) + by).coerceAtMost(255), (Color.green(c) + by).coerceAtMost(255), (Color.blue(c) + by).coerceAtMost(255))

    private fun keyView(key: Key): TextView {
        return TextView(context).apply {
            text = if (key.label == "⇧" && shift == 2) "⇪" else key.label
            gravity = Gravity.CENTER
            includeFontPadding = false
            textSize = when {
                key.small -> 11f
                key.label.length > 1 -> 13f
                portraitLayout -> 19f
                else -> 16f
            }
            typeface = if (key.modifier) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setTextColor(if (key.modifier) Color.rgb(190, 200, 218) else TEXT)
            background = keyBackground(if (key.modifier) MOD else KEY, KEY_PRESSED)
            if (key.label == "⇧" || key.label == "Ctrl" || key.label == "Alt") modifierViews += key.label to this
            setOnTouchListener(KeyTouch(key))
        }
    }

    /** Update only the modifier keycaps instead of rebuilding the whole keyboard. */
    private fun refreshModifiers() {
        modifierViews.forEach { (label, view) ->
            val active = (label == "⇧" && shift > 0) || (label == "Ctrl" && ctrl) || (label == "Alt" && alt)
            if (label == "⇧") view.text = if (shift == 2) "⇪" else "⇧"
            view.setTextColor(if (active) Color.WHITE else Color.rgb(190, 200, 218))
            view.background = if (active) keyBackground(ACCENT, Color.rgb(96, 160, 255)) else keyBackground(MOD, KEY_PRESSED)
        }
    }

    private inner class KeyTouch(private val key: Key) : View.OnTouchListener {
        private var downTime = 0L
        private var repeats = 0
        private var meta = 0
        private val repeater = object : Runnable {
            override fun run() {
                repeats++
                bridge.keyDown(key.code, meta, downTime, repeats)
                handler.postDelayed(this, 45)
            }
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            v.parent?.requestDisallowInterceptTouchEvent(true)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (key.action != null) return true
                    if (!bridge.ready) { onNotReady(); return true }
                    downTime = SystemClock.uptimeMillis()
                    repeats = 0
                    if (key.char != null) {
                        bridge.typeChar(key.char)
                    } else if (key.code != 0) {
                        meta = currentMeta()
                        bridge.keyDown(key.code, meta, downTime)
                        if (key.code in repeatable) handler.postDelayed(repeater, 380)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    handler.removeCallbacks(repeater)
                    if (key.action != null) {
                        if (e.actionMasked == MotionEvent.ACTION_UP) handler.post { key.action.invoke() }
                        return true
                    }
                    if (key.char == null && key.code != 0 && bridge.ready) bridge.keyUp(key.code, meta, downTime)
                    handler.post { consumeOneShotModifiers() }
                }
            }
            return true
        }
    }

    private fun currentMeta(): Int {
        var m = 0
        if (shift > 0) m = m or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (shift == 2) m = m or KeyEvent.META_CAPS_LOCK_ON
        if (ctrl) m = m or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (alt) m = m or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        return m
    }

    private fun toggleShift() {
        val now = SystemClock.uptimeMillis()
        shift = when {
            shift == 1 && now - lastShiftTap < 350 -> 2
            shift == 0 -> 1
            else -> 0
        }
        lastShiftTap = now
        refreshModifiers()
    }

    private fun consumeOneShotModifiers() {
        if (shift == 1 || ctrl || alt) {
            if (shift == 1) shift = 0
            ctrl = false; alt = false
            refreshModifiers()
        }
    }
}
