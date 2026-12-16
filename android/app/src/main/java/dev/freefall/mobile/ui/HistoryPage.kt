package dev.freefall.mobile.ui

import android.app.AlertDialog
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.freefall.mobile.core.Clocks
import dev.freefall.mobile.data.History
import dev.freefall.mobile.data.RunSummary
import dev.freefall.mobile.ui.Ui.margins
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Past runs with their per-action latency clocks (observation / transport / inference / dispatch / app response / feedback). */
class HistoryPage(activity: MainActivity) : Page(activity) {
    override val title = "History"
    private val ctx = activity
    private val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

    override val view: View = ScrollView(ctx).apply {
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 24))
            addView(Ui.text(ctx, "History", 28f, Ui.TEXT, true))
            addView(Ui.text(ctx, "Every task, action and latency clock. Stored only on this phone. Typed text is never stored, only its length.", 13f, Ui.MUTED), Ui.lp().margins(ctx, t = 4, b = 14))
            addView(list, Ui.lp())
            addView(Ui.outlineButton(ctx, "Clear history") {
                History.clear(activity.app.runsDir)
                onShow()
            }, Ui.lp().margins(ctx, t = 16))
        })
    }

    override fun onShow() {
        list.removeAllViews()
        val runs = History.list(activity.app.runsDir)
        if (runs.isEmpty()) {
            list.addView(Ui.text(ctx, "No runs yet.", 14f, Ui.MUTED))
            return
        }
        for (r in runs.take(50)) list.addView(card(r), Ui.lp().margins(ctx, b = 10))
    }

    private fun card(r: RunSummary): View {
        val c = Ui.card(ctx)
        c.setOnClickListener { detail(r) }
        c.addView(Ui.text(ctx, r.task.ifBlank { "(no task)" }, 15f, Ui.TEXT, true))
        val color = when (r.outcome) {
            "done" -> Ui.GOOD
            "stopped" -> Ui.WARN
            else -> Ui.BAD
        }
        val meta = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        meta.addView(Ui.chip(ctx, r.outcome.uppercase(), color, android.graphics.Color.BLACK), Ui.lp().margins(ctx, r = 8))
        meta.addView(Ui.text(ctx, "${fmt.format(Date(r.startedAt))} \u00B7 ${r.mode.lowercase()} \u00B7 ${r.actions.size} actions", 12f, Ui.MUTED))
        c.addView(meta, Ui.lp().margins(ctx, t = 8))
        if (r.model.isNotBlank()) c.addView(Ui.text(ctx, r.model, 12f, Ui.MUTED), Ui.lp().margins(ctx, t = 4))
        val avg = Clocks.NAMES.mapNotNull { n -> r.averageClock(n)?.let { "${n.replace("_", " ")} ${it.toInt()}ms" } }
        if (avg.isNotEmpty()) c.addView(Ui.text(ctx, "avg: " + avg.joinToString(" \u00B7 "), 11f, Ui.ACCENT), Ui.lp().margins(ctx, t = 4))
        if (r.detail.isNotBlank()) c.addView(Ui.text(ctx, r.detail, 12f, Ui.MUTED), Ui.lp().margins(ctx, t = 4))
        return c
    }

    private fun detail(r: RunSummary) {
        val sb = StringBuilder()
        sb.append("Task: ").append(r.task).append('\n')
        sb.append("Mode: ").append(r.mode).append("  Model: ").append(r.model).append('\n')
        sb.append("Outcome: ").append(r.outcome).append(" - ").append(r.detail).append("\n\n")
        for (a in r.actions) {
            sb.append("t").append(a.turn).append('.').append(a.index).append("  ").append(a.command).append('\n')
            sb.append("   ").append(a.verdict).append(if (a.executed) " / executed" else " / not executed").append(": ").append(a.result).append('\n')
            sb.append("   ").append(Clocks.NAMES.joinToString("  ") { n -> n.take(6) + " " + (a.clocks[n]?.let { "%.0f".format(it) } ?: "-") }).append(" ms")
            a.lineMs?.let { sb.append("  line ").append("%.0f".format(it)) }
            sb.append("\n\n")
        }
        val tv = TextView(ctx).apply {
            text = sb.toString()
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Ui.TEXT)
            setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 12), Ui.dp(ctx, 16), Ui.dp(ctx, 12))
        }
        AlertDialog.Builder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Run details")
            .setView(ScrollView(ctx).apply { addView(tv) })
            .setPositiveButton("Close", null)
            .show()
    }
}
