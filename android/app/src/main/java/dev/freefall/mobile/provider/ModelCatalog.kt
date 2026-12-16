package dev.freefall.mobile.provider

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

enum class VisionSource { METADATA, NAME_HEURISTIC, NONE }

data class ModelInfo(
    val id: String,
    val name: String,
    val ownedBy: String?,
    /** Release/creation time in epoch seconds when the API reports it. */
    val created: Long?,
    val vision: Boolean,
    val visionSource: VisionSource,
    /** False for embeddings, speech, image generation, moderation, rerankers. */
    val chatCapable: Boolean,
    val contextLength: Long? = null,
) {
    /** Numbers found in the id ("gpt-4.1-mini" -> [4, 1]); used to order models when no date is reported. */
    val versionKey: List<Int> by lazy {
        Regex("\\d+").findAll(id).mapNotNull { it.value.toIntOrNull() }.filter { it < 1000 }.toList()
    }
}

/**
 * Parses an OpenAI-compatible `GET /models` response (also tolerates OpenRouter-style metadata and a bare
 * array) and picks the "latest" model. Nothing about specific models is hard-coded except generic name
 * heuristics used ONLY when the API does not say whether a model accepts images.
 */
object ModelCatalog {
    private val NON_CHAT = Regex(
        "embed|whisper|tts|text-to-speech|transcri|moderation|rerank|dall-?e|image-gen|imagen|stable-diffusion|sdxl|flux|speech|audio-only|guard\\b|midjourney|veo|sora",
        RegexOption.IGNORE_CASE
    )
    private val VISION_NAME = Regex(
        "vision|[-_/]vl\\b|[-_]vl[-_]|vl-|4o|gpt-4\\.1|gpt-4\\.5|gpt-5|gpt-6|\\bo[134]\\b|o[134]-|gemini|claude|pixtral|llava|qwen.*vl|llama-?3\\.2-(?:11|90)b|llama-?4|gemma-?3|omni|minicpm-v|internvl|molmo|grok-(?:2-vision|4)|mistral-(?:medium|small)-3|multimodal",
        RegexOption.IGNORE_CASE
    )

    fun parse(json: String): List<ModelInfo> {
        val trimmed = json.trim()
        val arr: JSONArray = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            else -> {
                val o = JSONObject(trimmed)
                o.optJSONArray("data") ?: o.optJSONArray("models") ?: o.optJSONArray("result") ?: JSONArray()
            }
        }
        val out = ArrayList<ModelInfo>()
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            val o = when (item) {
                is JSONObject -> item
                is String -> JSONObject().put("id", item)
                else -> continue
            }
            val id = o.optString("id").ifBlank { o.optString("model") }.ifBlank { o.optString("name") }
            if (id.isBlank()) continue
            val (vision, source) = detectVision(id, o)
            out += ModelInfo(
                id = id,
                name = o.optString("name").ifBlank { id },
                ownedBy = o.optString("owned_by").ifBlank { null },
                created = parseCreated(o),
                vision = vision,
                visionSource = source,
                chatCapable = isChatCapable(id, o),
                contextLength = o.optLong("context_length", o.optLong("context_window", 0L)).takeIf { it > 0 },
            )
        }
        return out.distinctBy { it.id }
    }

    private fun isChatCapable(id: String, o: JSONObject): Boolean {
        val type = o.optString("type").ifBlank { o.optString("object_type") }.lowercase()
        if (type.isNotBlank() && type !in setOf("chat", "text", "language", "llm", "model", "chat.completion", "multimodal", "vision")) return false
        val outputs = modalities(o, listOf("output_modalities")) ?: modalities(o.optJSONObject("architecture"), listOf("output_modalities"))
        if (outputs != null && outputs.isNotEmpty() && "text" !in outputs) return false
        return !NON_CHAT.containsMatchIn(id)
    }

    private fun modalities(o: JSONObject?, keys: List<String>): Set<String>? {
        if (o == null) return null
        for (k in keys) {
            val a = o.optJSONArray(k) ?: continue
            return (0 until a.length()).map { a.optString(it).lowercase() }.toSet()
        }
        return null
    }

    private fun detectVision(id: String, o: JSONObject): Pair<Boolean, VisionSource> {
        for (k in listOf("supports_vision", "vision", "is_vision", "multimodal", "supports_images", "image_input")) {
            if (o.has(k) && o.opt(k) is Boolean) return o.getBoolean(k) to VisionSource.METADATA
        }
        o.optJSONObject("capabilities")?.let { c ->
            for (k in listOf("vision", "image_input", "images", "supports_vision")) {
                if (c.has(k) && c.opt(k) is Boolean) return c.getBoolean(k) to VisionSource.METADATA
            }
        }
        o.optJSONObject("features")?.let { c ->
            for (k in listOf("vision", "image_input")) {
                if (c.has(k) && c.opt(k) is Boolean) return c.getBoolean(k) to VisionSource.METADATA
            }
        }
        val inputs = modalities(o, listOf("input_modalities", "modalities", "supported_modalities", "input"))
            ?: modalities(o.optJSONObject("architecture"), listOf("input_modalities", "modalities"))
        if (inputs != null && inputs.isNotEmpty()) {
            return (inputs.any { it == "image" || it == "images" || it == "vision" || it == "image_url" }) to VisionSource.METADATA
        }
        o.optJSONObject("architecture")?.optString("modality")?.takeIf { it.isNotBlank() }?.let { m ->
            return m.substringBefore("->").contains("image", ignoreCase = true) to VisionSource.METADATA
        }
        return if (VISION_NAME.containsMatchIn(id)) true to VisionSource.NAME_HEURISTIC else false to VisionSource.NONE
    }

    private fun parseCreated(o: JSONObject): Long? {
        for (k in listOf("created", "created_at", "release_date", "released", "released_at", "publish_time")) {
            if (!o.has(k) || o.isNull(k)) continue
            val v = o.get(k)
            when (v) {
                is Number -> {
                    val n = v.toLong()
                    if (n <= 0) continue
                    return if (n > 100_000_000_000L) n / 1000 else n
                }
                is String -> parseDate(v)?.let { return it }
            }
        }
        return null
    }

    private fun parseDate(s: String): Long? {
        val t = s.trim()
        t.toLongOrNull()?.let { return if (it > 100_000_000_000L) it / 1000 else it }
        return try {
            Instant.parse(t).epochSecond
        } catch (_: Exception) {
            try {
                LocalDate.parse(t.take(10)).atStartOfDay().toEpochSecond(ZoneOffset.UTC)
            } catch (_: Exception) {
                null
            }
        }
    }

    private val comparator = Comparator<ModelInfo> { a, b ->
        val c = (a.created ?: 0L).compareTo(b.created ?: 0L)
        if (c != 0) return@Comparator c
        val n = maxOf(a.versionKey.size, b.versionKey.size)
        for (i in 0 until n) {
            val d = (a.versionKey.getOrNull(i) ?: -1).compareTo(b.versionKey.getOrNull(i) ?: -1)
            if (d != 0) return@Comparator d
        }
        a.id.compareTo(b.id)
    }

    /** Newest first. Release date (when reported) wins, then the version numbers in the id. */
    fun sortedLatestFirst(models: List<ModelInfo>): List<ModelInfo> = models.sortedWith(comparator.reversed())

    /**
     * The default model: the latest chat model that can see images (screen understanding needs vision).
     * If no vision model exists, the latest chat model (the agent then works from the accessibility
     * element table only).
     */
    fun pickLatest(models: List<ModelInfo>, preferVision: Boolean = true): ModelInfo? {
        val chat = models.filter { it.chatCapable }.ifEmpty { models }
        val vision = chat.filter { it.vision }
        val pool = if (preferVision && vision.isNotEmpty()) vision else chat
        return pool.maxWithOrNull(comparator)
    }
}
