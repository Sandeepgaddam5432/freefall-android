package dev.freefall.mobile.ui

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.freefall.mobile.agent.AgentListener
import dev.freefall.mobile.agent.AgentState
import dev.freefall.mobile.agent.AgentStatus
import dev.freefall.mobile.agent.StartResult
import dev.freefall.mobile.android.Perms
import dev.freefall.mobile.core.Mode
import dev.freefall.mobile.ui.Ui.margins

class HomePage(activity: MainActivity) : Page(activity), AgentListener {
    override val title = "Home"
    private val ctx = activity
    private val app get() = activity.app

    private val banner = Ui.card(ctx)
    private val statusCard = Ui.card(ctx)
    private val dot = View(ctx)
    private val stateText = Ui.text(ctx, "Ready", 18f, Ui.TEXT, true)
    private val messageText = Ui.text(ctx, "", 14f, Ui.MUTED)
    private val taskText = Ui.text(ctx, "", 13f, Ui.ACCENT)
    private val stopBtn = Ui.button(ctx, "STOP", Ui.BAD) { app.controller.stop("Stopped with the Stop button") }
    private val pauseBtn = Ui.outlineButton(ctx, "Pause") {
        if (app.controller.isPaused) app.controller.resume() else app.controller.pause("Paused with the Pause button")
    }
    private val modeButtons = LinkedHashMap<Mode, TextView>()
    private val modeHelp = Ui.text(ctx, "", 12f, Ui.MUTED)
    private val modelLine = Ui.text(ctx, "", 13f, Ui.MUTED)
    private val input = EditText(ctx)
    private val feedText = Ui.text(ctx, "", 13f, Ui.MUTED)
    private val warn = Ui.text(ctx, "", 13f, Ui.WARN)

    override val view: View = ScrollView(ctx).apply {
        isFillViewport = true
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 24))
            build(this)
        })
    }

    private fun build(root: LinearLayout) {
        root.addView(Ui.text(ctx, "Freefall", 28f, Ui.TEXT, true))
        root.addView(Ui.text(ctx, "Talk or type. Your phone does it.", 14f, Ui.MUTED), Ui.lp().margins(ctx, t = 4, b = 14))

        banner.background = Ui.rounded(ctx, 0xFF3A2B12.toInt(), 18, Ui.WARN)
        banner.addView(Ui.text(ctx, "Finish setup to let Freefall see and control the screen", 14f, Ui.WARN, true))
        banner.addView(Ui.button(ctx, "Open setup", Ui.WARN, Color.BLACK) { activity.showSetup() }, Ui.lp().margins(ctx, t = 10))
        root.addView(banner, Ui.lp().margins(ctx, b = 12))

        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(dot, Ui.lp(Ui.dp(ctx, 12), Ui.dp(ctx, 12)).margins(ctx, r = 10))
        head.addView(stateText)
        statusCard.addView(head)
        statusCard.addView(messageText, Ui.lp().margins(ctx, t = 6))
        statusCard.addView(taskText, Ui.lp().margins(ctx, t = 4))
        val controls = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        controls.addView(pauseBtn, Ui.lp(0, weight = 1f).margins(ctx, r = 6))
        controls.addView(stopBtn, Ui.lp(0, weight = 1f).margins(ctx, l = 6))
        statusCard.addView(controls, Ui.lp().margins(ctx, t = 12))
        root.addView(statusCard, Ui.lp().margins(ctx, b = 12))

        val modeRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        for (m in Mode.values()) {
            val b = Ui.text(ctx, m.label, 14f, Ui.MUTED, true).apply {
                gravity = Gravity.CENTER
                setPadding(0, Ui.dp(ctx, 11), 0, Ui.dp(ctx, 11))
                setOnClickListener { pickMode(m) }
            }
            modeButtons[m] = b
            modeRow.addView(b, Ui.lp(0, weight = 1f).margins(ctx, l = 3, r = 3))
        }
        root.addView(modeRow)
        root.addView(modeHelp, Ui.lp().margins(ctx, t = 6, b = 4))
        root.addView(modelLine, Ui.lp().margins(ctx, b = 12))

        input.apply {
            hint = "What should Freefall do?"
            setHintTextColor(Ui.MUTED)
            setTextColor(Ui.TEXT)
            textSize = 16f
            background = Ui.rounded(ctx, Ui.SURFACE, 16, 0xFF33406A.toInt())
            setPadding(Ui.dp(ctx, 14), Ui.dp(ctx, 12), Ui.dp(ctx, 14), Ui.dp(ctx, 12))
            minLines = 2
            maxLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            gravity = Gravity.TOP
        }
        root.addView(input, Ui.lp())
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Ui.outlineButton(ctx, "\uD83C\uDFA4  Speak") {
            ctx.startActivity(Intent(ctx, VoiceActivity::class.java))
        }, Ui.lp(0, weight = 1f).margins(ctx, r = 6))
        row.addView(Ui.button(ctx, "Run") { run() }, Ui.lp(0, weight = 1f).margins(ctx, l = 6))
        root.addView(row, Ui.lp().margins(ctx, t = 10))
        root.addView(warn, Ui.lp().margins(ctx, t = 8))

        val chips = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        for (ex in listOf("go home", "open Settings", "scroll down")) {
            chips.addView(Ui.chip(ctx, ex, Ui.SURFACE2, Ui.TEXT).apply { setOnClickListener { input.setText(ex) } }, Ui.lp().margins(ctx, r = 8))
        }
        root.addView(chips, Ui.lp().margins(ctx, t = 10))

        root.addView(Ui.text(ctx, "Activity", 13f, Ui.MUTED, true), Ui.lp().margins(ctx, t = 20, b = 6))
        val feedCard = Ui.card(ctx)
        feedCard.addView(feedText)
        root.addView(feedCard, Ui.lp())
    }

    private fun pickMode(m: Mode) {
        if (app.controller.isRunning) return
        if (m == Mode.LIVE && !app.liveArmed) {
            AlertDialog.Builder(ctx, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Arm Live mode?")
                .setMessage(
                    "In Live mode Freefall will really tap, swipe, type and open apps on this phone while it works.\n\n" +
                        "Safety: it asks before anything that sends, deletes or pays. Press volume-down twice, tap the red Stop, or use the notification Stop to halt it instantly. Touching the screen pauses it."
                )
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Arm Live mode") { _, _ ->
                    app.liveArmed = true
                    app.settings.mode = Mode.LIVE
                    render()
                }.show()
            return
        }
        app.settings.mode = m
        render()
    }

    private fun run() {
        val text = input.text.toString().trim()
        when (val r = app.submitTask(text, "text")) {
            is StartResult.Refused -> {
                warn.text = r.reason
                warn.visibility = View.VISIBLE
            }
            StartResult.Started -> {
                warn.visibility = View.GONE
                input.setText("")
            }
        }
    }

    override fun onShow() {
        app.controller.removeListener(this)
        app.controller.addListener(this)
        render()
    }

    override fun onHide() {
        app.controller.removeListener(this)
    }

    override fun onStatus(status: AgentStatus) {
        activity.runOnUiThread { render() }
    }

    override fun onFeed(line: String) {
        activity.runOnUiThread { renderFeed() }
    }

    private fun renderFeed() {
        feedText.text = app.controller.feed.takeLast(14).joinToString("\n").ifBlank { "Nothing yet. Run a command to see what Freefall does, step by step." }
    }

    private fun render() {
        val s = app.controller.status
        val color = when (s.state) {
            AgentState.IDLE, AgentState.DONE -> Ui.GOOD
            AgentState.THINKING, AgentState.ACTING -> Ui.ACCENT
            AgentState.CONFIRMING, AgentState.PAUSED -> Ui.WARN
            AgentState.STOPPED, AgentState.ERROR -> Ui.BAD
        }
        dot.background = Ui.rounded(ctx, color, 6)
        stateText.text = s.state.label
        messageText.text = s.message
        messageText.visibility = if (s.message.isBlank()) View.GONE else View.VISIBLE
        taskText.text = if (s.task.isBlank()) "" else "Task: ${s.task}"
        taskText.visibility = if (s.task.isBlank()) View.GONE else View.VISIBLE
        val active = s.state.active
        stopBtn.visibility = if (active) View.VISIBLE else View.GONE
        pauseBtn.visibility = if (active) View.VISIBLE else View.GONE
        (pauseBtn as TextView).text = if (s.state == AgentState.PAUSED) "Resume" else "Pause"
        banner.visibility = if (Perms.requiredMissing(ctx)) View.VISIBLE else View.GONE

        val mode = app.settings.mode
        for ((m, b) in modeButtons) {
            val sel = m == mode
            b.setTextColor(if (sel) Color.WHITE else Ui.MUTED)
            b.background = Ui.rounded(ctx, if (sel) (if (m == Mode.LIVE) 0xFFB3402F.toInt() else Ui.ACCENT) else Ui.SURFACE, 12)
        }
        modeHelp.text = when (mode) {
            Mode.DRY_RUN -> "Dry-run: plans one step on your real screen and shows where it would act. Touches nothing."
            Mode.LIVE -> "Live: really taps, types and opens apps. Asks before sending, deleting or paying."
            Mode.GUIDE -> "Guide: explains and points at the right control. Never taps or types."
        }
        val model = app.settings.selectedModel()
        modelLine.text = when {
            app.settings.modelId.isBlank() -> "No model yet. Open Settings, add your base URL and key, then fetch models."
            model == null -> "Model: ${app.settings.modelId}"
            model.vision -> "Model: ${model.id} \u00B7 sees the screen (vision)"
            else -> "Model: ${model.id} \u00B7 text only (uses the element list, no screenshots)"
        }
        renderFeed()
    }
}
