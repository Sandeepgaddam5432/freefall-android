package dev.freefall.mobile.ui

import android.graphics.Color
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.freefall.mobile.android.Perms
import dev.freefall.mobile.ui.Ui.margins

/** Permissions onboarding: what each permission is for, its live status, and a direct jump to the right screen. */
class SetupPage(activity: MainActivity) : Page(activity) {
    override val title = "Setup"
    private val ctx = activity

    private class Row(val chip: TextView, val button: TextView)

    private val rows = LinkedHashMap<String, Row>()
    private val cont = Ui.button(ctx, "Continue") { activity.app.settings.onboardingDone = true; activity.showHome() }
    private val contHint = Ui.text(ctx, "", 12f, Ui.WARN)

    override val view: View = ScrollView(ctx).apply {
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 28))
            build(this)
        })
    }

    private fun build(root: LinearLayout) {
        root.addView(Ui.text(ctx, "Set up Freefall", 28f, Ui.TEXT, true))
        root.addView(
            Ui.text(ctx, "Freefall only gets the access below, and only uses it while a task you started is running. Each button takes you straight to the right screen.", 14f, Ui.MUTED),
            Ui.lp().margins(ctx, t = 4, b = 8)
        )
        permission(root, "acc", "1. Accessibility service (required)",
            "This is how Freefall reads what is on screen and taps, swipes and types for you. It also lets volume-down x2 stop everything instantly. Turn on \"Freefall\" in the list.") { Perms.openAccessibility(ctx) }
        permission(root, "ovl", "2. Display over other apps (required)",
            "Shows the floating Stop / mic button and the \"ask first\" card on top of any app, and lets voice start from anywhere.") { Perms.openOverlay(ctx) }
        permission(root, "not", "3. Notifications (recommended)",
            "Shows the persistent notification with a STOP button while a task runs, so you can always halt it from the shade.") { Perms.requestNotifications(activity) }
        permission(root, "mic", "4. Microphone (for voice)",
            "Only used when you tap the mic. Speech is recognised by the system recogniser, on-device when a language pack is installed.") { Perms.requestMic(activity) }

        val help = Ui.card(ctx)
        help.addView(Ui.text(ctx, "Accessibility switch greyed out?", 15f, Ui.TEXT, true))
        help.addView(
            Ui.text(ctx, "Android 13+ blocks accessibility for apps installed from a file. Open App info, tap the \u22EE menu (top right), choose \"Allow restricted settings\", then go back and turn the service on.", 13f, Ui.MUTED),
            Ui.lp().margins(ctx, t = 6, b = 10)
        )
        help.addView(Ui.outlineButton(ctx, "Open App info") { Perms.openAppInfo(ctx) })
        root.addView(help, Ui.lp().margins(ctx, t = 14))

        root.addView(cont, Ui.lp().margins(ctx, t = 18))
        root.addView(contHint, Ui.lp().margins(ctx, t = 6))
    }

    private fun permission(root: LinearLayout, key: String, title: String, why: String, action: () -> Unit) {
        val c = Ui.card(ctx)
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        head.addView(Ui.text(ctx, title, 15f, Ui.TEXT, true), Ui.lp(0, weight = 1f))
        val chip = Ui.chip(ctx, "NEEDED", Ui.WARN, Color.BLACK)
        head.addView(chip)
        c.addView(head)
        c.addView(Ui.text(ctx, why, 13f, Ui.MUTED), Ui.lp().margins(ctx, t = 6, b = 10))
        val b = Ui.button(ctx, "Grant") { action() }
        c.addView(b)
        root.addView(c, Ui.lp().margins(ctx, t = 12))
        rows[key] = Row(chip, b)
    }

    override fun onShow() {
        val state = mapOf(
            "acc" to Perms.accessibilityEnabled(ctx),
            "ovl" to Perms.overlayGranted(ctx),
            "not" to Perms.notificationsGranted(ctx),
            "mic" to Perms.micGranted(ctx),
        )
        for ((k, granted) in state) {
            val r = rows[k] ?: continue
            r.chip.text = if (granted) "GRANTED" else if (k == "acc" || k == "ovl") "NEEDED" else "OPTIONAL"
            r.chip.background = Ui.rounded(ctx, if (granted) Ui.GOOD else if (k == "acc" || k == "ovl") Ui.WARN else 0xFF444C66.toInt(), 8)
            r.chip.setTextColor(if (granted || k == "acc" || k == "ovl") Color.BLACK else Color.WHITE)
            r.button.text = if (granted) "Granted \u2713 (open settings)" else "Grant"
            r.button.alpha = if (granted) 0.6f else 1f
        }
        val ok = state["acc"] == true && state["ovl"] == true
        cont.isEnabled = ok
        cont.alpha = if (ok) 1f else 0.4f
        contHint.text = if (ok) "" else "Accessibility and Display-over-apps are required before Freefall can act."
    }
}
