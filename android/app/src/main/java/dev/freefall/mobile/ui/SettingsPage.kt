package dev.freefall.mobile.ui

import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import dev.freefall.mobile.core.Redact
import dev.freefall.mobile.provider.CancelToken
import dev.freefall.mobile.provider.ModelCatalog
import dev.freefall.mobile.provider.ModelInfo
import dev.freefall.mobile.provider.ProviderException
import dev.freefall.mobile.provider.VisionSource
import dev.freefall.mobile.ui.Ui.margins
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsPage(activity: MainActivity) : Page(activity) {
    override val title = "Settings"
    private val ctx = activity
    private val app get() = activity.app
    private val s get() = app.settings

    private val baseUrl = inputField("https://your-provider.example/v1", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
    private val apiKey = inputField("Paste API key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
    private val keyStatus = Ui.text(ctx, "", 12f, Ui.MUTED)
    private val fetchStatus = Ui.text(ctx, "", 13f, Ui.MUTED)
    private val filter = inputField("Filter models", InputType.TYPE_CLASS_TEXT)
    private val modelList = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val modelSummary = Ui.text(ctx, "", 12f, Ui.MUTED)
    private val autoLatest = Switch(ctx)
    private val confirmations = Switch(ctx)
    private val floating = Switch(ctx)
    private val offline = Switch(ctx)
    private val voiceLang = inputField("Voice language, e.g. te-IN, hi-IN, en-US (blank = phone default)", InputType.TYPE_CLASS_TEXT)
    private val shotButtons = LinkedHashMap<String, TextView>()
    private val turnsText = Ui.text(ctx, "", 15f, Ui.TEXT, true)
    private val retriesText = Ui.text(ctx, "", 15f, Ui.TEXT, true)
    private var fetching = false
    private var filterText = ""

    private fun inputField(hintText: String, type: Int) = EditText(ctx).apply {
        hint = hintText
        setHintTextColor(Ui.MUTED)
        setTextColor(Ui.TEXT)
        textSize = 15f
        inputType = type
        isSingleLine = true
        background = Ui.rounded(ctx, Ui.SURFACE2, 12)
        setPadding(Ui.dp(ctx, 12), Ui.dp(ctx, 11), Ui.dp(ctx, 12), Ui.dp(ctx, 11))
    }

    override val view: View = ScrollView(ctx).apply {
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 16), Ui.dp(ctx, 32))
            build(this)
        })
    }

    private fun section(root: LinearLayout, name: String): LinearLayout {
        root.addView(Ui.text(ctx, name, 13f, Ui.ACCENT, true), Ui.lp().margins(ctx, t = 18, b = 8))
        val c = Ui.card(ctx)
        root.addView(c, Ui.lp())
        return c
    }

    private fun switchRow(parent: LinearLayout, label: String, sub: String, sw: Switch, onChange: (Boolean) -> Unit) {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(Ui.text(ctx, label, 15f, Ui.TEXT, true))
        col.addView(Ui.text(ctx, sub, 12f, Ui.MUTED), Ui.lp().margins(ctx, t = 2))
        row.addView(col, Ui.lp(0, weight = 1f))
        row.addView(sw)
        sw.setOnCheckedChangeListener { b, v -> if (b.isPressed) onChange(v) }
        parent.addView(row, Ui.lp().margins(ctx, t = 8, b = 8))
    }

    private fun stepper(parent: LinearLayout, label: String, value: TextView, minus: () -> Unit, plus: () -> Unit) {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(Ui.text(ctx, label, 15f, Ui.TEXT, true), Ui.lp(0, weight = 1f))
        row.addView(Ui.outlineButton(ctx, "\u2212") { minus() }, Ui.lp(Ui.dp(ctx, 44)))
        value.gravity = Gravity.CENTER
        row.addView(value, Ui.lp(Ui.dp(ctx, 44)))
        row.addView(Ui.outlineButton(ctx, "+") { plus() }, Ui.lp(Ui.dp(ctx, 44)))
        parent.addView(row, Ui.lp().margins(ctx, t = 8, b = 8))
    }

    private fun build(root: LinearLayout) {
        root.addView(Ui.text(ctx, "Settings", 28f, Ui.TEXT, true))

        val prov = section(root, "MODEL PROVIDER (OpenAI-compatible)")
        prov.addView(Ui.text(ctx, "Base URL", 12f, Ui.MUTED))
        prov.addView(baseUrl, Ui.lp().margins(ctx, t = 4, b = 10))
        prov.addView(Ui.text(ctx, "API key", 12f, Ui.MUTED))
        prov.addView(apiKey, Ui.lp().margins(ctx, t = 4))
        prov.addView(keyStatus, Ui.lp().margins(ctx, t = 4, b = 10))
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Ui.button(ctx, "Save & fetch models") { saveAndFetch() }, Ui.lp(0, weight = 1f).margins(ctx, r = 6))
        row.addView(Ui.outlineButton(ctx, "Clear key") {
            app.secure.clearApiKey()
            Redact.clearRegistered()
            apiKey.setText("")
            refreshKeyStatus()
        }, Ui.lp(0, weight = 1f).margins(ctx, l = 6))
        prov.addView(row)
        prov.addView(fetchStatus, Ui.lp().margins(ctx, t = 8))
        prov.addView(
            Ui.text(ctx, "The key is encrypted with the Android Keystore and only ever sent to this base URL. Use https.", 12f, Ui.MUTED),
            Ui.lp().margins(ctx, t = 6)
        )

        val models = section(root, "MODELS")
        switchRow(models, "Always use the latest model", "After each refresh the newest vision-capable model is selected.", autoLatest) {
            s.autoLatest = it
            if (it) {
                ModelCatalog.pickLatest(s.cachedModels)?.let { m -> s.modelId = m.id }
                renderModels()
            }
        }
        models.addView(modelSummary, Ui.lp().margins(ctx, t = 6, b = 8))
        filter.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                filterText = e?.toString().orEmpty()
                renderModels()
            }
        })
        models.addView(filter, Ui.lp().margins(ctx, b = 8))
        models.addView(modelList, Ui.lp())

        val shots = section(root, "SCREENSHOTS TO THE MODEL")
        val shotRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        for ((key, name) in listOf("auto" to "Auto (vision models)", "on" to "Always", "off" to "Never")) {
            val b = Ui.text(ctx, name, 12f, Ui.MUTED, true).apply {
                gravity = Gravity.CENTER
                setPadding(Ui.dp(ctx, 4), Ui.dp(ctx, 11), Ui.dp(ctx, 4), Ui.dp(ctx, 11))
                setOnClickListener { s.screenshotMode = key; renderShots() }
            }
            shotButtons[key] = b
            shotRow.addView(b, Ui.lp(0, weight = 1f).margins(ctx, l = 3, r = 3))
        }
        shots.addView(shotRow)
        shots.addView(
            Ui.text(ctx, "Screenshots leave the phone only to your provider, only while a task runs. 'Never' sends just the accessibility element list.", 12f, Ui.MUTED),
            Ui.lp().margins(ctx, t = 8)
        )

        val agent = section(root, "AGENT")
        switchRow(agent, "Ask before risky actions", "Send, delete, pay, passwords. Destructive system actions always ask.", confirmations) { s.confirmations = it }
        stepper(agent, "Max steps per task", turnsText, { s.maxTurnsLive -= 1; renderSteppers() }, { s.maxTurnsLive += 1; renderSteppers() })
        stepper(agent, "Silent retries on failure", retriesText, { s.maxRetries -= 1; renderSteppers() }, { s.maxRetries += 1; renderSteppers() })

        val voice = section(root, "VOICE")
        voice.addView(voiceLang, Ui.lp().margins(ctx, b = 8))
        switchRow(voice, "Prefer on-device recognition", "Keeps audio on the phone when a language pack is installed.", offline) { s.preferOnDeviceStt = it }

        val disp = section(root, "DISPLAY")
        switchRow(disp, "Floating Stop / mic button", "Always reachable over other apps while the accessibility service is on.", floating) {
            s.showFloatingButton = it
            dev.freefall.mobile.android.FreefallAccessibilityService.instance?.overlayController()?.setPillVisible(it)
        }

        root.addView(Ui.outlineButton(ctx, "Permissions & setup") { activity.showSetup() }, Ui.lp().margins(ctx, t = 18))
        root.addView(
            Ui.text(ctx, "Freefall for Android \u00B7 MIT \u00B7 port of github.com/walidboulanouar/freefall", 11f, Ui.MUTED).apply { gravity = Gravity.CENTER },
            Ui.lp().margins(ctx, t = 14)
        )
    }

    override fun onShow() {
        baseUrl.setText(s.baseUrl)
        voiceLang.setText(s.voiceLanguage)
        autoLatest.isChecked = s.autoLatest
        confirmations.isChecked = s.confirmations
        floating.isChecked = s.showFloatingButton
        offline.isChecked = s.preferOnDeviceStt
        refreshKeyStatus()
        renderShots()
        renderSteppers()
        renderModels()
    }

    override fun onHide() {
        s.baseUrl = baseUrl.text.toString()
        s.voiceLanguage = voiceLang.text.toString()
    }

    private fun refreshKeyStatus() {
        val has = !app.secure.getApiKey().isNullOrBlank()
        keyStatus.text = if (has) "\u2713 A key is saved (encrypted). Paste a new one to replace it." else "No key saved yet."
        keyStatus.setTextColor(if (has) Ui.GOOD else Ui.MUTED)
    }

    private fun renderShots() {
        for ((k, b) in shotButtons) {
            val sel = s.screenshotMode == k
            b.setTextColor(if (sel) Color.WHITE else Ui.MUTED)
            b.background = Ui.rounded(ctx, if (sel) Ui.ACCENT else Ui.SURFACE2, 10)
        }
    }

    private fun renderSteppers() {
        turnsText.text = s.maxTurnsLive.toString()
        retriesText.text = s.maxRetries.toString()
    }

    private fun saveAndFetch() {
        if (fetching) return
        s.baseUrl = baseUrl.text.toString()
        s.voiceLanguage = voiceLang.text.toString()
        val typed = apiKey.text.toString().trim()
        if (typed.isNotEmpty()) {
            app.secure.putApiKey(typed)
            Redact.register(typed)
            apiKey.setText("")
        }
        refreshKeyStatus()
        fetching = true
        fetchStatus.setTextColor(Ui.MUTED)
        fetchStatus.text = "Fetching models..."
        Thread {
            var error: String? = null
            var models: List<ModelInfo> = emptyList()
            try {
                var retries = 0
                val provider = app.buildProvider { attempt, _, _ -> retries = attempt }
                models = provider.listModels(CancelToken())
                if (models.isEmpty()) error = "The provider returned an empty model list."
                else s.applyModels(models)
            } catch (e: ProviderException) {
                error = e.userMessage()
            } catch (e: Exception) {
                error = "Unexpected error: " + Redact.redact(e.message ?: e.javaClass.simpleName)
            }
            activity.runOnUiThread {
                fetching = false
                if (error != null) {
                    fetchStatus.setTextColor(Ui.BAD)
                    fetchStatus.text = error
                } else {
                    fetchStatus.setTextColor(Ui.GOOD)
                    fetchStatus.text = "\u2713 ${models.size} models fetched. Selected: ${s.modelId}"
                }
                renderModels()
            }
        }.start()
    }

    private fun renderModels() {
        modelList.removeAllViews()
        val all = s.cachedModels.filter { it.chatCapable }
        val latest = ModelCatalog.pickLatest(all)
        val vision = all.count { it.vision }
        modelSummary.text = if (all.isEmpty()) "No models yet. Save your URL and key, then fetch." else
            "${all.size} chat models \u00B7 $vision can see images \u00B7 selected: ${s.modelId.ifBlank { "none" }}"
        val q = filterText.trim().lowercase()
        val sorted = ModelCatalog.sortedLatestFirst(all).filter { q.isEmpty() || it.id.lowercase().contains(q) }
        val fmt = SimpleDateFormat("MMM yyyy", Locale.getDefault())
        for (m in sorted.take(60)) {
            val selected = m.id == s.modelId
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = Ui.rounded(ctx, if (selected) 0xFF22325F.toInt() else Ui.SURFACE2, 12, if (selected) Ui.ACCENT else null)
                setPadding(Ui.dp(ctx, 12), Ui.dp(ctx, 10), Ui.dp(ctx, 12), Ui.dp(ctx, 10))
                setOnClickListener {
                    s.modelId = m.id
                    s.autoLatest = false
                    autoLatest.isChecked = false
                    renderModels()
                }
            }
            row.addView(Ui.text(ctx, (if (selected) "\u25CF " else "\u25CB ") + m.id, 14f, Ui.TEXT, true))
            val chips = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            if (m.id == latest?.id) chips.addView(Ui.chip(ctx, "LATEST", Ui.GOOD, Color.BLACK), Ui.lp().margins(ctx, r = 6))
            when {
                m.vision && m.visionSource == VisionSource.METADATA -> chips.addView(Ui.chip(ctx, "VISION", Ui.ACCENT), Ui.lp().margins(ctx, r = 6))
                m.vision -> chips.addView(Ui.chip(ctx, "VISION?", 0xFF6B5BB0.toInt()), Ui.lp().margins(ctx, r = 6))
                else -> chips.addView(Ui.chip(ctx, "TEXT ONLY", 0xFF444C66.toInt()), Ui.lp().margins(ctx, r = 6))
            }
            m.created?.let { chips.addView(Ui.text(ctx, fmt.format(Date(it * 1000)), 11f, Ui.MUTED)) }
            row.addView(chips, Ui.lp().margins(ctx, t = 6))
            modelList.addView(row, Ui.lp().margins(ctx, b = 8))
        }
        if (sorted.size > 60) modelList.addView(Ui.text(ctx, "Showing 60 of ${sorted.size}. Use the filter to narrow down.", 12f, Ui.MUTED))
    }
}
