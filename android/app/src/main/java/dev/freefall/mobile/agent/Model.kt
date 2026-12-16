package dev.freefall.mobile.agent

import dev.freefall.mobile.core.Command
import dev.freefall.mobile.core.Mode
import dev.freefall.mobile.core.TargetInfo
import kotlin.math.roundToInt

/** One on-screen element from the accessibility tree. Bounds are in real screen pixels. */
data class UiElement(
    val id: Int,
    val role: String,
    val label: String,
    val hint: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val password: Boolean,
    val focused: Boolean,
    val checked: Boolean?,
    val scrollable: Boolean,
    val packageName: String?,
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val area: Long get() = (right - left).toLong() * (bottom - top).toLong()
    fun contains(x: Int, y: Int) = x in left until right && y in top until bottom
    fun displayLabel(): String = label.ifBlank { hint }

    fun toTarget() = TargetInfo(
        label = displayLabel().ifBlank { null },
        role = role,
        hint = hint.ifBlank { null },
        isPassword = password,
        isEditable = editable,
        packageName = packageName,
    )
}

/**
 * What the model sees for one turn. The screenshot is downscaled: [scale] = screenshot pixels per screen
 * pixel, so model coordinates divide by [scale] to get real screen pixels.
 */
class Observation(
    val screenWidth: Int,
    val screenHeight: Int,
    val shotWidth: Int,
    val shotHeight: Int,
    val scale: Float,
    val jpeg: ByteArray?,
    val elements: List<UiElement>,
    val foregroundPackage: String?,
    val capturedNs: Long,
    val note: String? = null,
) {
    fun toScreenX(x: Int): Int = (x / scale).roundToInt().coerceIn(0, screenWidth - 1)
    fun toScreenY(y: Int): Int = (y / scale).roundToInt().coerceIn(0, screenHeight - 1)
    fun toShotX(x: Int): Int = (x * scale).roundToInt()
    fun toShotY(y: Int): Int = (y * scale).roundToInt()
    fun element(id: Int): UiElement? = elements.firstOrNull { it.id == id }

    /** Smallest element containing a real-screen point, preferring ones the user could act on. */
    fun hit(sx: Int, sy: Int): UiElement? {
        val inside = elements.filter { it.contains(sx, sy) }
        val actionable = inside.filter { it.clickable || it.editable || it.displayLabel().isNotBlank() }
        return (actionable.ifEmpty { inside }).minByOrNull { it.area }
    }

    companion object {
        /** Used for instant commands, which need no screenshot or element table. */
        fun blank(w: Int, h: Int, nowNs: Long) = Observation(w, h, w, h, 1f, null, emptyList(), null, nowNs)
    }
}

data class ExecResult(val ok: Boolean, val message: String)

/** Everything the agent needs from the phone. Implemented by the accessibility service; faked in tests. */
interface Device {
    fun screenSize(): Pair<Int, Int>
    fun observe(wantScreenshot: Boolean): Observation?
    fun execute(cmd: Command, obs: Observation): ExecResult

    /** Shows the companion marker where an action is about to land (also in dry-run and guide). */
    fun showTarget(cmd: Command, obs: Observation, label: String, dryRun: Boolean)

    /** Blocks until the user answers. false = denied, timed out or cancelled (never auto-allow). */
    fun confirm(reason: String, description: String, timeoutMs: Long): Boolean
    fun cancelConfirm()

    /** Monotonic ns of the first UI change after [sinceNs], or null if none within [timeoutMs]. */
    fun awaitUiChange(sinceNs: Long, timeoutMs: Long): Long?
    fun awaitSettle(quietMs: Long, maxMs: Long)
    fun say(text: String)
}

data class AgentConfig(
    val model: String,
    val vision: Boolean,
    val mode: Mode,
    val confirmations: Boolean,
    val maxTurns: Int,
    val maxTokens: Int = 400,
)

enum class AgentState(val label: String, val active: Boolean) {
    IDLE("Ready", false),
    THINKING("Thinking", true),
    ACTING("Working", true),
    CONFIRMING("Waiting for you", true),
    PAUSED("Paused", true),
    DONE("Done", false),
    STOPPED("Stopped", false),
    ERROR("Error", false),
}

data class AgentStatus(
    val state: AgentState,
    val message: String,
    val task: String = "",
    val turn: Int = 0,
    val mode: Mode = Mode.DRY_RUN,
)

interface AgentListener {
    fun onStatus(status: AgentStatus)
    fun onFeed(line: String) {}
}

sealed class StartResult {
    object Started : StartResult()
    data class Refused(val reason: String) : StartResult()
}

object Describe {
    fun command(cmd: Command, target: TargetInfo?): String {
        val name = target?.label?.takeIf { it.isNotBlank() }?.let { " \"${it.take(40)}\"" } ?: ""
        return when (cmd) {
            is Command.Tap -> when {
                cmd.long -> "long-press$name at ${cmd.x},${cmd.y}"
                cmd.count == 2 -> "double-tap$name at ${cmd.x},${cmd.y}"
                else -> "tap$name at ${cmd.x},${cmd.y}"
            }
            is Command.ElPress -> "tap element #${cmd.id}$name"
            is Command.ElType -> "type into element #${cmd.id}$name (${cmd.text.length} chars)"
            is Command.TypeText -> "type ${cmd.text.length} characters"
            is Command.Swipe -> "swipe ${cmd.x1},${cmd.y1} -> ${cmd.x2},${cmd.y2}"
            is Command.Scroll -> "scroll ${if (cmd.dy > 0) "down" else if (cmd.dy < 0) "up" else if (cmd.dx > 0) "right" else "left"}"
            is Command.Press -> "press ${cmd.key.word}"
            is Command.Open -> "open ${cmd.target.take(60)}"
            is Command.Wait -> "wait ${cmd.ms} ms"
            is Command.Say -> "say"
            is Command.Note -> "note"
            is Command.Done -> "done"
            is Command.PointAt -> "point at ${cmd.x},${cmd.y} ${cmd.label}"
            is Command.PointEl -> "point at element #${cmd.id} ${cmd.label}"
        }
    }

    /** Log form of a command: typed text is reduced to its length. */
    fun logForm(raw: String, cmd: Command): String = when (cmd) {
        is Command.TypeText -> "type <${cmd.text.length} chars>"
        is Command.ElType -> "type #${cmd.id} <${cmd.text.length} chars>"
        else -> raw
    }
}
