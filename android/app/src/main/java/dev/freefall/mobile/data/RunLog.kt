package dev.freefall.mobile.data

import dev.freefall.mobile.core.Redact
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Local-only JSONL log of timings and events (port of `telemetry.py`). One file per session under `runs/`,
 * each line a JSON object with `t` (session seconds), `type` and fields. Screenshots are never stored.
 * Typed text is NOT stored (only its length) because a phone types passwords and messages.
 * Everything is passed through [Redact] so a key can never land in a log.
 */
class RunLog(dir: File, val sessionId: String = newId(), private val nowNs: () -> Long = System::nanoTime) {
    private val t0 = nowNs()
    val file: File = File(dir, "$sessionId.jsonl")
    private var out: FileOutputStream? = null

    init {
        dir.mkdirs()
        out = FileOutputStream(file, true)
    }

    @Synchronized
    fun event(type: String, fields: Map<String, Any?> = emptyMap()) {
        val o = JSONObject()
        o.put("t", Math.round((nowNs() - t0) / 1e5) / 1e4)
        o.put("wall", System.currentTimeMillis())
        o.put("type", type)
        for ((k, v) in fields) {
            when (v) {
                null -> o.put(k, JSONObject.NULL)
                is Map<*, *> -> o.put(k, JSONObject(v.entries.associate { it.key.toString() to (it.value ?: JSONObject.NULL) }))
                is String -> o.put(k, Redact.redact(v))
                else -> o.put(k, v)
            }
        }
        try {
            out?.write((o.toString() + "\n").toByteArray(Charsets.UTF_8))
            out?.flush()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun close() {
        try {
            out?.close()
        } catch (_: Exception) {
        }
        out = null
    }

    companion object {
        fun newId(): String =
            SimpleDateFormat("yyyyMMdd-HHmmss-", Locale.US).format(Date()) + UUID.randomUUID().toString().take(6)
    }
}

data class ActionRecord(
    val turn: Int,
    val index: Int,
    val command: String,
    val verdict: String,
    val executed: Boolean,
    val result: String,
    val clocks: Map<String, Double?>,
    val lineMs: Double?,
)

data class RunSummary(
    val id: String,
    val file: File,
    val startedAt: Long,
    val task: String,
    val mode: String,
    val model: String,
    val outcome: String,
    val detail: String,
    val turns: Int,
    val actions: List<ActionRecord>,
) {
    fun averageClock(name: String): Double? =
        actions.mapNotNull { it.clocks[name] }.takeIf { it.isNotEmpty() }?.average()
}

object History {
    fun list(dir: File): List<RunSummary> =
        (dir.listFiles { f -> f.name.endsWith(".jsonl") } ?: emptyArray())
            .sortedByDescending { it.name }
            .mapNotNull { read(it) }

    fun read(file: File): RunSummary? {
        var task = ""
        var mode = ""
        var model = ""
        var outcome = "unfinished"
        var detail = ""
        var started = file.lastModified()
        var turns = 0
        val actions = ArrayList<ActionRecord>()
        try {
            file.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                val o = try {
                    JSONObject(line)
                } catch (_: Exception) {
                    return@forEachLine
                }
                when (o.optString("type")) {
                    "session_start" -> {
                        task = o.optString("task")
                        mode = o.optString("mode")
                        model = o.optString("model")
                        started = o.optLong("wall", started)
                    }
                    "turn" -> turns = maxOf(turns, o.optInt("turn"))
                    "action" -> {
                        val c = o.optJSONObject("clocks")
                        val clocks = linkedMapOf<String, Double?>()
                        for (name in dev.freefall.mobile.core.Clocks.NAMES) {
                            clocks[name] = if (c != null && c.has(name) && !c.isNull(name)) c.getDouble(name) else null
                        }
                        actions += ActionRecord(
                            turn = o.optInt("turn"),
                            index = o.optInt("index"),
                            command = o.optString("command"),
                            verdict = o.optString("verdict"),
                            executed = o.optBoolean("executed"),
                            result = o.optString("result"),
                            clocks = clocks,
                            lineMs = if (o.has("line_ms") && !o.isNull("line_ms")) o.getDouble("line_ms") else null,
                        )
                    }
                    "session_end" -> {
                        outcome = o.optString("outcome", outcome)
                        detail = o.optString("detail")
                    }
                }
            }
        } catch (_: Exception) {
            return null
        }
        return RunSummary(file.nameWithoutExtension, file, started, task, mode, model, outcome, detail, turns, actions)
    }

    fun clear(dir: File) {
        dir.listFiles()?.forEach { if (it.name.endsWith(".jsonl")) it.delete() }
    }
}
