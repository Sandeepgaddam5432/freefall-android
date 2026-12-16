package dev.freefall.mobile.core

import kotlin.math.roundToInt

/**
 * Line-command grammar for Android. Ported from Freefall's `commands.py`: one command per line,
 * a line is executed the moment its newline arrives, and the parser is lenient with what models
 * actually write (bullets, numbering, backticks, code fences, `click(10, 20)`, commas, smart quotes).
 *
 *   click X Y [long] [x2]      double X Y       long X Y
 *   swipe X1 Y1 X2 Y2 [MS]     scroll X Y DX DY   (DY > 0 scrolls the content down)
 *   type "text"                type #N "text"     (append to focus / replace element text)
 *   press back|home|recents|notifications|settings|lock|enter     press #N | click #N
 *   open "Maps" | open "https://example.com"      wait MS
 *   say "text"   note "text"   done "summary"     point X Y ["label"] | point #N   (guide)
 *
 * Coordinates are pixels of the screenshot the model was shown (origin top-left).
 */
sealed class Command {
    data class Tap(val x: Int, val y: Int, val count: Int = 1, val long: Boolean = false) : Command()
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val durationMs: Int = 350) : Command()
    data class Scroll(val x: Int, val y: Int, val dx: Int, val dy: Int) : Command()
    data class TypeText(val text: String) : Command()
    data class ElPress(val id: Int) : Command()
    data class ElType(val id: Int, val text: String) : Command()
    data class Press(val key: SystemKey) : Command()
    data class Open(val target: String) : Command()
    data class Wait(val ms: Int) : Command()
    data class Say(val text: String) : Command()
    data class Note(val text: String) : Command()
    data class Done(val summary: String) : Command()
    data class PointAt(val x: Int, val y: Int, val label: String) : Command()
    data class PointEl(val id: Int, val label: String) : Command()

    /** Commands that change the phone or the outside world. Guide mode refuses all of them. */
    val mutating: Boolean
        get() = when (this) {
            is Tap, is Swipe, is Scroll, is TypeText, is ElPress, is ElType, is Press, is Open -> true
            else -> false
        }

    val usesPointer: Boolean
        get() = this is Tap || this is Swipe || this is Scroll || this is PointAt
}

enum class SystemKey(val word: String) {
    BACK("back"), HOME("home"), RECENTS("recents"), NOTIFICATIONS("notifications"),
    QUICK_SETTINGS("settings"), LOCK("lock"), ENTER("enter");

    companion object {
        private val aliases = mapOf(
            "back" to BACK, "home" to HOME, "recents" to RECENTS, "recent" to RECENTS,
            "overview" to RECENTS, "notifications" to NOTIFICATIONS, "notification" to NOTIFICATIONS,
            "settings" to QUICK_SETTINGS, "quicksettings" to QUICK_SETTINGS, "lock" to LOCK,
            "enter" to ENTER, "return" to ENTER, "search" to ENTER, "go" to ENTER
        )

        fun parse(word: String): SystemKey? = aliases[word.lowercase().replace("_", "").replace("-", "")]
    }
}

sealed class ParsedLine {
    abstract val raw: String

    data class Ok(override val raw: String, val command: Command) : ParsedLine()
    data class Invalid(override val raw: String, val reason: String) : ParsedLine()
}

object CommandLimits {
    const val MAX_WAIT_MS = 10_000
    const val MAX_TYPE_CHARS = 2_000
    const val MAX_OPEN_CHARS = 200
    const val MAX_LABEL_CHARS = 120
    const val MAX_ELEMENT_ID = 100_000
    const val MAX_COMMANDS_PER_TURN = 6
}

/**
 * Incremental parser: [feed] chunks as they stream in; complete lines come back immediately.
 * [bounds] (screenshot width/height) rejects coordinates outside the picture; [elementIds] rejects
 * `#N` references that were not in the element table the model saw.
 */
class LineParser(
    private val bounds: Pair<Int, Int>? = null,
    private val elementIds: Set<Int>? = null,
) {
    private val buffer = StringBuilder()
    val prose = mutableListOf<String>()

    fun feed(chunk: String): List<ParsedLine> {
        buffer.append(chunk)
        val out = mutableListOf<ParsedLine>()
        while (true) {
            val nl = buffer.indexOf("\n")
            if (nl < 0) break
            val line = buffer.substring(0, nl)
            buffer.delete(0, nl + 1)
            parseLine(line)?.let(out::add)
        }
        return out
    }

    fun finish(): List<ParsedLine> {
        val rest = buffer.toString()
        buffer.setLength(0)
        return parseLine(rest)?.let { listOf(it) } ?: emptyList()
    }

    fun parseLine(line: String): ParsedLine? {
        var s = normalize(line)
        if (s.isEmpty() || s.startsWith("```")) return null
        s = s.replace(BULLET, "").trim().trim('`').trim()
        if (s.isEmpty()) return null
        CALL_FORM.matchEntire(s)?.let { m ->
            val args = m.groupValues[2]
            s = m.groupValues[1] + " " + (if ('"' in args) args else args.replace(',', ' '))
        }
        s = s.replace(Regex("(?<=\\d),\\s*(?=-?\\d)"), " ")
        val sp = s.indexOfFirst { it.isWhitespace() }
        val rawVerb = (if (sp < 0) s else s.substring(0, sp)).lowercase().trimEnd(':')
        val rest = if (sp < 0) "" else s.substring(sp + 1).trim()
        val verb = ALIASES[rawVerb] ?: rawVerb
        if (verb !in VERBS) {
            prose += s
            return null
        }
        return try {
            ParsedLine.Ok(s, build(verb, rest))
        } catch (e: CommandError) {
            ParsedLine.Invalid(s, e.message ?: "invalid command")
        }
    }

    private class CommandError(message: String) : Exception(message)

    private fun fail(msg: String): Nothing = throw CommandError(msg)

    private fun num(token: String?, name: String): Int {
        val v = token?.toDoubleOrNull() ?: fail("$name must be a number")
        if (v.isNaN() || v.isInfinite()) fail("$name must be a finite number")
        return v.roundToInt()
    }

    private fun x(token: String?): Int {
        val v = num(token, "x")
        if (v < 0) fail("x is negative")
        bounds?.let { if (v >= it.first) fail("x=$v is outside the screenshot (width ${it.first})") }
        return v
    }

    private fun y(token: String?): Int {
        val v = num(token, "y")
        if (v < 0) fail("y is negative")
        bounds?.let { if (v >= it.second) fail("y=$v is outside the screenshot (height ${it.second})") }
        return v
    }

    private fun elementRef(token: String?): Int? {
        val m = token?.let { ELEMENT.matchEntire(it) } ?: return null
        val id = m.groupValues[1].toInt()
        if (id > CommandLimits.MAX_ELEMENT_ID) fail("element id too large")
        elementIds?.let { if (id !in it) fail("element #$id is not in the element table") }
        return id
    }

    private fun quoted(rest: String, verb: String, allowBare: Boolean = false): Pair<String, String> {
        val t = rest.trim()
        if (t.startsWith("\"")) {
            val sb = StringBuilder()
            var i = 1
            while (i < t.length) {
                val c = t[i]
                when {
                    c == '\\' && i + 1 < t.length -> {
                        when (val n = t[i + 1]) {
                            'n' -> sb.append('\n')
                            't' -> sb.append('\t')
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            else -> sb.append('\\').append(n)
                        }
                        i += 2
                    }
                    c == '"' -> return sb.toString() to t.substring(i + 1).trim()
                    else -> {
                        sb.append(c)
                        i++
                    }
                }
            }
            fail("$verb has an unterminated quote")
        }
        if (allowBare && t.isNotEmpty()) return t to ""
        fail("$verb needs a quoted string")
    }

    private fun build(verb: String, rest: String): Command {
        val tok = rest.split(WS).filter { it.isNotEmpty() }
        return when (verb) {
            "click" -> {
                elementRef(tok.firstOrNull())?.let { return Command.ElPress(it) }
                if (tok.size < 2) fail("click needs X Y or #N")
                val flags = tok.drop(2).map { it.lowercase() }
                val long = "long" in flags || "right" in flags
                val count = flags.firstNotNullOfOrNull { f -> Regex("x(\\d)").matchEntire(f)?.groupValues?.get(1)?.toInt() } ?: 1
                Command.Tap(x(tok[0]), y(tok[1]), count.coerceIn(1, 3), long)
            }
            "double" -> {
                elementRef(tok.firstOrNull())?.let { return Command.ElPress(it) }
                if (tok.size < 2) fail("double needs X Y")
                Command.Tap(x(tok[0]), y(tok[1]), 2, false)
            }
            "long" -> {
                if (tok.size < 2) fail("long needs X Y")
                Command.Tap(x(tok[0]), y(tok[1]), 1, true)
            }
            "swipe" -> {
                if (tok.size < 4) fail("swipe needs X1 Y1 X2 Y2")
                val ms = tok.getOrNull(4)?.let { num(it, "duration") }?.coerceIn(80, 2000) ?: 350
                Command.Swipe(x(tok[0]), y(tok[1]), x(tok[2]), y(tok[3]), ms)
            }
            "scroll" -> {
                if (tok.size < 4) fail("scroll needs X Y DX DY")
                Command.Scroll(x(tok[0]), y(tok[1]), num(tok[2], "dx"), num(tok[3], "dy"))
            }
            "type" -> {
                val first = tok.firstOrNull()
                val el = elementRef(first)
                if (el != null) {
                    val after = rest.substring(first!!.length).trim()
                    val (text, _) = quoted(after, "type")
                    checkText(text)
                    Command.ElType(el, text)
                } else {
                    val (text, _) = quoted(rest, "type", allowBare = false)
                    checkText(text)
                    Command.TypeText(text)
                }
            }
            "press" -> {
                elementRef(tok.firstOrNull())?.let { return Command.ElPress(it) }
                val word = tok.firstOrNull() ?: fail("press needs a key")
                Command.Press(SystemKey.parse(word) ?: fail("unknown key \"$word\" (use back, home, recents, notifications, settings, lock, enter)"))
            }
            "open" -> {
                val (target, _) = quoted(rest, "open", allowBare = true)
                if (target.isBlank()) fail("open needs a name or link")
                if (target.length > CommandLimits.MAX_OPEN_CHARS) fail("open target too long")
                Command.Open(target.trim())
            }
            "wait" -> {
                val ms = num(tok.firstOrNull(), "wait")
                if (ms < 0) fail("wait is negative")
                Command.Wait(ms.coerceAtMost(CommandLimits.MAX_WAIT_MS))
            }
            "say" -> Command.Say(quoted(rest, "say", allowBare = true).first.take(1000))
            "note" -> Command.Note(quoted(rest, "note", allowBare = true).first.take(500))
            "done" -> Command.Done(quoted(rest, "done", allowBare = true).first.take(1000))
            "point" -> {
                val el = elementRef(tok.firstOrNull())
                if (el != null) {
                    val after = rest.substring(tok[0].length).trim()
                    val label = if (after.startsWith("\"")) quoted(after, "point").first else after
                    Command.PointEl(el, label.take(CommandLimits.MAX_LABEL_CHARS))
                } else {
                    if (tok.size < 2) fail("point needs X Y or #N")
                    val xv = x(tok[0])
                    val yv = y(tok[1])
                    val after = rest.substringAfter(tok[1], "").trim()
                    val label = if (after.startsWith("\"")) quoted(after, "point").first else after
                    Command.PointAt(xv, yv, label.take(CommandLimits.MAX_LABEL_CHARS))
                }
            }
            else -> fail("unknown command")
        }
    }

    private fun checkText(text: String) {
        if (text.length > CommandLimits.MAX_TYPE_CHARS) fail("typed text longer than ${CommandLimits.MAX_TYPE_CHARS} characters")
    }

    companion object {
        private val WS = Regex("\\s+")
        private val BULLET = Regex("^(?:[-*\u2022]\\s+|\\d+[.)]\\s+)")
        private val CALL_FORM = Regex("^([A-Za-z_]+)\\((.*)\\)$")
        private val ELEMENT = Regex("#(\\d{1,6})")
        private val VERBS = setOf(
            "click", "double", "long", "swipe", "scroll", "type", "press", "open", "wait",
            "say", "note", "done", "point"
        )
        private val ALIASES = mapOf(
            "tap" to "click", "touch" to "click", "doubleclick" to "double", "double_click" to "double",
            "dblclick" to "double", "tap_and_hold" to "long", "longpress" to "long", "long_press" to "long",
            "hold" to "long", "drag" to "swipe", "fling" to "swipe", "key" to "press", "keypress" to "press",
            "launch" to "open", "start" to "open", "sleep" to "wait", "finish" to "done", "write" to "type",
            "input" to "type", "speak" to "say", "highlight" to "point"
        )

        private fun normalize(line: String): String = line
            .replace('\u201C', '"').replace('\u201D', '"').replace('\u2018', '\'').replace('\u2019', '\'')
            .trim()
    }
}
