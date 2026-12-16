package dev.freefall.mobile.android

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import dev.freefall.mobile.FreefallApp
import dev.freefall.mobile.agent.AgentListener
import dev.freefall.mobile.agent.AgentState
import dev.freefall.mobile.agent.AgentStatus
import dev.freefall.mobile.agent.Observation
import dev.freefall.mobile.core.Command
import dev.freefall.mobile.ui.Ui
import dev.freefall.mobile.ui.Ui.margins
import dev.freefall.mobile.ui.VoiceActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * On-screen companion: a draggable pill (state, mic, pause/resume, STOP), a confirmation card and a
 * target marker that shows where an action is about to land. Windows are TYPE_APPLICATION_OVERLAY when the
 * "display over other apps" permission is granted, otherwise TYPE_ACCESSIBILITY_OVERLAY (no permission
 * needed, same behaviour). Everything here runs on the main thread; public methods are thread-safe.
 */
class Overlay(private val service: AccessibilityService) : AgentListener {
    private val main = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val ctx: Context get() = service

    private var pill: LinearLayout? = null
    private var dot: View? = null
    private var label: TextView? = null
    private var pauseBtn: TextView? = null
    private var stopBtn: TextView? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var card: LinearLayout? = null
    private var marker: MarkerView? = null
    private var attached = false
    private var hiddenForCapture = false
    private var pendingConfirm: CountDownLatch? = null

    @Volatile
    private var confirmResult = false

    private fun overlayType(): Int =
        if (Settings.canDrawOverlays(ctx)) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY

    fun attach() {
        main.post {
            if (attached) return@post
            attached = true
            marker = MarkerView(ctx).also {
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                )
                safeAdd(it, lp)
            }
            if (FreefallApp.instance.settings.showFloatingButton) buildPill()
            FreefallApp.instance.controller.addListener(this)
        }
    }

    fun detach() {
        main.post {
            FreefallApp.instance.controller.removeListener(this)
            listOfNotNull(pill, card, marker).forEach { safeRemove(it) }
            pill = null
            card = null
            marker = null
            attached = false
        }
    }

    fun setPillVisible(show: Boolean) {
        main.post {
            if (show && pill == null && attached) buildPill()
            if (!show) {
                pill?.let { safeRemove(it) }
                pill = null
            }
        }
    }

    private fun safeAdd(v: View, lp: WindowManager.LayoutParams) {
        try {
            wm.addView(v, lp)
        } catch (_: Exception) {
        }
    }

    private fun safeRemove(v: View) {
        try {
            wm.removeView(v)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildPill() {
        val c = ctx
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.rounded(c, 0xEE141B2E.toInt(), 22, 0xFF33406A.toInt())
            setPadding(Ui.dp(c, 12), Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6))
        }
        val d = View(c).apply { background = Ui.rounded(c, Ui.GOOD, 6) }
        row.addView(d, Ui.lp(Ui.dp(c, 10), Ui.dp(c, 10)).margins(c, r = 8))
        val l = Ui.text(c, "Freefall", 13f, Ui.TEXT, true)
        row.addView(l, Ui.lp(h = LinearLayout.LayoutParams.WRAP_CONTENT).margins(c, r = 10))
        val mic = pillButton("\uD83C\uDFA4", Ui.SURFACE2) {
            try {
                service.startActivity(Intent(service, VoiceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {
            }
        }
        row.addView(mic, Ui.lp(Ui.dp(c, 36), Ui.dp(c, 36)).margins(c, r = 4))
        val pb = pillButton("\u23F8", Ui.SURFACE2) {
            val ctl = FreefallApp.instance.controller
            if (ctl.isPaused) ctl.resume() else ctl.pause("Paused with the floating button")
        }
        row.addView(pb, Ui.lp(Ui.dp(c, 36), Ui.dp(c, 36)).margins(c, r = 4))
        val sb = pillButton("\u25A0", Ui.BAD) { FreefallApp.instance.controller.stop("Stopped with the floating button") }
        row.addView(sb, Ui.lp(Ui.dp(c, 36), Ui.dp(c, 36)))
        pill = row
        dot = d
        label = l
        pauseBtn = pb
        stopBtn = sb

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = Ui.dp(c, 8)
            y = Ui.dp(c, 120)
        }
        pillParams = lp
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        l.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX - (e.rawX - downX).toInt()
                    lp.y = startY + (e.rawY - downY).toInt()
                    try {
                        wm.updateViewLayout(row, lp)
                    } catch (_: Exception) {
                    }
                }
            }
            true
        }
        safeAdd(row, lp)
        renderStatus(FreefallApp.instance.controller.status)
    }

    private fun pillButton(glyph: String, bg: Int, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            text = glyph
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = Ui.rounded(ctx, bg, 18)
            setOnClickListener { onClick() }
        }

    override fun onStatus(status: AgentStatus) {
        main.post { renderStatus(status) }
    }

    private fun renderStatus(s: AgentStatus) {
        val color = when (s.state) {
            AgentState.IDLE, AgentState.DONE -> Ui.GOOD
            AgentState.THINKING, AgentState.ACTING -> Ui.ACCENT
            AgentState.CONFIRMING, AgentState.PAUSED -> Ui.WARN
            AgentState.STOPPED, AgentState.ERROR -> Ui.BAD
        }
        dot?.background = Ui.rounded(ctx, color, 6)
        label?.text = if (s.state == AgentState.IDLE) "Freefall" else s.state.label
        val active = s.state.active
        stopBtn?.visibility = if (active) View.VISIBLE else View.GONE
        pauseBtn?.visibility = if (active) View.VISIBLE else View.GONE
        pauseBtn?.text = if (s.state == AgentState.PAUSED) "\u25B6" else "\u23F8"
        if (!active) {
            marker?.clear()
            dismissCard(false)
        }
    }

    // ------------------------------------------------------------------------------ capture hiding

    /** Hides every Freefall window so the screenshot shows only the user's app. */
    fun hideForCapture() {
        val latch = CountDownLatch(1)
        main.post {
            hiddenForCapture = true
            listOfNotNull(pill, card, marker).forEach { it.visibility = View.INVISIBLE }
            latch.countDown()
        }
        latch.await(500, TimeUnit.MILLISECONDS)
        Thread.sleep(70)
    }

    fun showAfterCapture() {
        main.post {
            hiddenForCapture = false
            listOfNotNull(pill, card, marker).forEach { it.visibility = View.VISIBLE }
        }
    }

    // ------------------------------------------------------------------------------------ marker

    fun showMarker(cmd: Command, obs: Observation, text: String, dry: Boolean) {
        main.post { marker?.show(cmd, obs, text, dry) }
    }

    // ------------------------------------------------------------------------------- confirmation

    /** Blocks the calling (agent) thread until the user answers. Timeout or cancel = deny. */
    fun confirm(reason: String, description: String, timeoutMs: Long): Boolean {
        val latch = CountDownLatch(1)
        confirmResult = false
        pendingConfirm = latch
        main.post { showCard(reason, description, timeoutMs, latch) }
        val answered = latch.await(timeoutMs + 500, TimeUnit.MILLISECONDS)
        main.post { dismissCard(false) }
        pendingConfirm = null
        return answered && confirmResult
    }

    fun cancelConfirm() {
        confirmResult = false
        pendingConfirm?.countDown()
    }

    private fun showCard(reason: String, description: String, timeoutMs: Long, latch: CountDownLatch) {
        dismissCard(false)
        val c = ctx
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.rounded(c, 0xF2141B2E.toInt(), 20, Ui.WARN)
            setPadding(Ui.dp(c, 16), Ui.dp(c, 14), Ui.dp(c, 16), Ui.dp(c, 14))
        }
        box.addView(Ui.text(c, "Freefall wants to ask first", 12f, Ui.WARN, true))
        box.addView(Ui.text(c, description, 16f, Ui.TEXT, true), Ui.lp().margins(c, t = 6))
        box.addView(Ui.text(c, reason, 13f, Ui.MUTED), Ui.lp().margins(c, t = 4))
        val secs = Ui.text(c, "Auto-deny in ${timeoutMs / 1000}s", 12f, Ui.MUTED)
        box.addView(secs, Ui.lp().margins(c, t = 8))
        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Ui.button(c, "Deny", Ui.SURFACE2) {
            confirmResult = false
            latch.countDown()
        }, Ui.lp(0, weight = 1f).margins(c, r = 6))
        row.addView(Ui.button(c, "Allow", Ui.WARN, Color.BLACK) {
            confirmResult = true
            latch.countDown()
        }, Ui.lp(0, weight = 1f).margins(c, l = 6))
        box.addView(row, Ui.lp().margins(c, t = 12))
        val lp = WindowManager.LayoutParams(
            (c.resources.displayMetrics.widthPixels * 0.92f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = Ui.dp(c, 48)
        }
        card = box
        safeAdd(box, lp)
        val end = System.currentTimeMillis() + timeoutMs
        val tick = object : Runnable {
            override fun run() {
                if (card !== box) return
                val left = ((end - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
                secs.text = "Auto-deny in ${left}s"
                if (left > 0) main.postDelayed(this, 500)
            }
        }
        main.postDelayed(tick, 500)
    }

    private fun dismissCard(@Suppress("UNUSED_PARAMETER") unused: Boolean) {
        card?.let { safeRemove(it) }
        card = null
    }
}

/** Full-screen, non-touchable view that draws the companion marker (ring / arrow / highlight + label). */
class MarkerView(context: Context) : View(context) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6f }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 15f * resources.displayMetrics.scaledDensity }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val handler = Handler(Looper.getMainLooper())
    private var cmd: Command? = null
    private var obs: Observation? = null
    private var text = ""
    private var dry = false
    private var shownAt = 0L
    private val hide = Runnable { clear() }

    fun show(c: Command, o: Observation, label: String, isDry: Boolean) {
        cmd = c; obs = o; text = label; dry = isDry; shownAt = System.currentTimeMillis()
        handler.removeCallbacks(hide)
        handler.postDelayed(hide, 2500)
        visibility = VISIBLE
        invalidate()
    }

    fun clear() {
        cmd = null
        handler.removeCallbacks(hide)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val c = cmd ?: return
        val o = obs ?: return
        val color = if (dry) 0xFFFFB84D.toInt() else 0xFF5B8CFF.toInt()
        ring.color = color
        fill.color = (color and 0x00FFFFFF) or 0x33000000
        val phase = ((System.currentTimeMillis() - shownAt) % 900) / 900f
        var tx = -1f
        var ty = -1f
        when (c) {
            is Command.Tap -> { tx = o.toScreenX(c.x).toFloat(); ty = o.toScreenY(c.y).toFloat(); circle(canvas, tx, ty, phase) }
            is Command.PointAt -> { tx = o.toScreenX(c.x).toFloat(); ty = o.toScreenY(c.y).toFloat(); circle(canvas, tx, ty, phase) }
            is Command.ElPress -> o.element(c.id)?.let { e -> rect(canvas, e.left, e.top, e.right, e.bottom); tx = e.centerX.toFloat(); ty = e.top.toFloat() }
            is Command.ElType -> o.element(c.id)?.let { e -> rect(canvas, e.left, e.top, e.right, e.bottom); tx = e.centerX.toFloat(); ty = e.top.toFloat() }
            is Command.PointEl -> o.element(c.id)?.let { e -> rect(canvas, e.left, e.top, e.right, e.bottom); tx = e.centerX.toFloat(); ty = e.top.toFloat() }
            is Command.Swipe -> {
                val x1 = o.toScreenX(c.x1).toFloat(); val y1 = o.toScreenY(c.y1).toFloat()
                val x2 = o.toScreenX(c.x2).toFloat(); val y2 = o.toScreenY(c.y2).toFloat()
                canvas.drawLine(x1, y1, x2, y2, ring); canvas.drawCircle(x2, y2, 22f, fill); canvas.drawCircle(x2, y2, 22f, ring)
                tx = x2; ty = y2
            }
            is Command.Scroll -> {
                val x = o.toScreenX(c.x).toFloat(); val y = o.toScreenY(c.y).toFloat()
                val len = 160f
                val y2 = y - Math.signum(c.dy.toFloat()) * len
                canvas.drawLine(x, y, x, y2, ring); canvas.drawCircle(x, y2, 22f, ring)
                tx = x; ty = y
            }
            else -> Unit
        }
        if (tx >= 0 && text.isNotBlank()) label(canvas, tx, ty, text, color)
        postInvalidateOnAnimation()
    }

    private fun circle(canvas: Canvas, x: Float, y: Float, phase: Float) {
        canvas.drawCircle(x, y, 34f + 26f * phase, fill)
        canvas.drawCircle(x, y, 34f, ring)
        fill.alpha = 255
        canvas.drawCircle(x, y, 8f, fill.apply { color = ring.color })
    }

    private fun rect(canvas: Canvas, l: Int, t: Int, r: Int, b: Int) {
        val rf = RectF(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat())
        canvas.drawRoundRect(rf, 16f, 16f, fill)
        canvas.drawRoundRect(rf, 16f, 16f, ring)
    }

    private fun label(canvas: Canvas, x: Float, y: Float, s: String, color: Int) {
        val t = (if (dry) "DRY-RUN: " else "") + s.take(60)
        val w = textPaint.measureText(t)
        val pad = 18f
        val left = (x - w / 2 - pad).coerceIn(8f, (width - w - 2 * pad - 8f).coerceAtLeast(8f))
        val top = (y - 110f).coerceAtLeast(80f)
        pillPaint.color = color
        canvas.drawRoundRect(RectF(left, top, left + w + 2 * pad, top + 64f), 30f, 30f, pillPaint)
        canvas.drawText(t, left + pad, top + 42f, textPaint)
    }
}
