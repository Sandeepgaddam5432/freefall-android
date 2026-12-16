package dev.freefall.mobile.data

import android.content.Context
import android.content.SharedPreferences
import dev.freefall.mobile.BuildConfig
import dev.freefall.mobile.core.Mode
import dev.freefall.mobile.provider.ModelCatalog
import dev.freefall.mobile.provider.ModelInfo
import dev.freefall.mobile.provider.VisionSource
import org.json.JSONArray
import org.json.JSONObject

/** Plain (non-secret) settings. The API key lives in [SecureStore], never here. */
class Settings(context: Context) {
    private val p: SharedPreferences = context.applicationContext.getSharedPreferences("freefall_settings", Context.MODE_PRIVATE)

    var baseUrl: String
        get() = p.getString("base_url", null) ?: BuildConfig.DEFAULT_BASE_URL
        set(v) = p.edit().putString("base_url", v.trim()).apply()

    var modelId: String
        get() = p.getString("model_id", "") ?: ""
        set(v) = p.edit().putString("model_id", v).apply()

    /** When true the latest (vision-capable) model is re-selected after every model refresh. */
    var autoLatest: Boolean
        get() = p.getBoolean("auto_latest", true)
        set(v) = p.edit().putBoolean("auto_latest", v).apply()

    var mode: Mode
        get() = Mode.parse(p.getString("mode", Mode.DRY_RUN.name))
        set(v) = p.edit().putString("mode", v.name).apply()

    var confirmations: Boolean
        get() = p.getBoolean("confirmations", true)
        set(v) = p.edit().putBoolean("confirmations", v).apply()

    var maxTurnsLive: Int
        get() = p.getInt("max_turns_live", 12).coerceIn(1, 40)
        set(v) = p.edit().putInt("max_turns_live", v.coerceIn(1, 40)).apply()

    var maxRetries: Int
        get() = p.getInt("max_retries", 3).coerceIn(0, 5)
        set(v) = p.edit().putInt("max_retries", v.coerceIn(0, 5)).apply()

    var voiceLanguage: String
        get() = p.getString("voice_lang", "") ?: ""
        set(v) = p.edit().putString("voice_lang", v.trim()).apply()

    var preferOnDeviceStt: Boolean
        get() = p.getBoolean("stt_offline", true)
        set(v) = p.edit().putBoolean("stt_offline", v).apply()

    /** "auto" = send screenshots only to models flagged as vision-capable; "on" / "off" force it. */
    var screenshotMode: String
        get() = p.getString("screenshots", "auto") ?: "auto"
        set(v) = p.edit().putString("screenshots", v).apply()

    var showFloatingButton: Boolean
        get() = p.getBoolean("floating", true)
        set(v) = p.edit().putBoolean("floating", v).apply()

    var onboardingDone: Boolean
        get() = p.getBoolean("onboarding_done", false)
        set(v) = p.edit().putBoolean("onboarding_done", v).apply()

    var modelsFetchedAt: Long
        get() = p.getLong("models_at", 0L)
        set(v) = p.edit().putLong("models_at", v).apply()

    var cachedModels: List<ModelInfo>
        get() = try {
            val arr = JSONArray(p.getString("models_cache", "[]"))
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                ModelInfo(
                    id = o.getString("id"),
                    name = o.optString("name", o.getString("id")),
                    ownedBy = o.optString("owned_by").ifBlank { null },
                    created = if (o.has("created")) o.getLong("created") else null,
                    vision = o.optBoolean("vision"),
                    visionSource = VisionSource.valueOf(o.optString("vs", "NONE")),
                    chatCapable = o.optBoolean("chat", true),
                    contextLength = if (o.has("ctx")) o.getLong("ctx") else null,
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
        set(list) {
            val arr = JSONArray()
            for (m in list) {
                val o = JSONObject().put("id", m.id).put("name", m.name).put("vision", m.vision)
                    .put("vs", m.visionSource.name).put("chat", m.chatCapable)
                m.ownedBy?.let { o.put("owned_by", it) }
                m.created?.let { o.put("created", it) }
                m.contextLength?.let { o.put("ctx", it) }
                arr.put(o)
            }
            p.edit().putString("models_cache", arr.toString()).apply()
        }

    /** Applies a fresh model list: stores it and (if auto-latest) selects the latest. Returns the selected id. */
    fun applyModels(models: List<ModelInfo>): String {
        cachedModels = models
        modelsFetchedAt = System.currentTimeMillis()
        val ids = models.map { it.id }.toSet()
        if (autoLatest || modelId.isBlank() || modelId !in ids) {
            ModelCatalog.pickLatest(models)?.let { modelId = it.id }
        }
        return modelId
    }

    fun selectedModel(): ModelInfo? = cachedModels.firstOrNull { it.id == modelId }
}
