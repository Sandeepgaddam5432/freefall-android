package dev.freefall.mobile.core

/**
 * Instant commands: a tiny English grammar matched BEFORE any model call (port of `instant.py`).
 * A match becomes ordinary command lines which then go through the same safety gate and mode as lines
 * a model wrote. Anything that merely looks like one of these but is really a task ("open settings and
 * turn on dark mode") returns null and goes to the model.
 *
 *   go back | go home | recent apps | notifications | quick settings | lock screen
 *   open <app>        scroll up|down [N] | page down | page up      type <text>
 */
object InstantCommands {
    const val NOTCH_PX = 220
    const val DEFAULT_NOTCHES = 3
    const val MAX_NOTCHES = 20
    private const val MAX_OPEN_CHARS = 60

    private val tasky = Regex("\\b(and|then|in|into|on|onto|to|with|for|from|at|about|after|before|until|so|that|which|if)\\b|[,;:!?]", RegexOption.IGNORE_CASE)
    private val polite = Regex("^(?:please\\s+|hey\\s+freefall[,\\s]+|freefall[,\\s]+|can you\\s+|could you\\s+)+", RegexOption.IGNORE_CASE)
    private val politeSuffix = Regex("\\splease[.!]*$", RegexOption.IGNORE_CASE)
    private val article = Regex("^(a|an|the|my|some|this|that|new)\\b", RegexOption.IGNORE_CASE)
    private val openName = Regex("^[\\w .'&+~/-]+$")
    private val scroll = Regex("^scroll\\s+(up|down)(?:\\s+(?:by\\s+)?(\\d{1,3})(?:\\s+(?:times|notches|steps))?|\\s+(a\\s+(?:little\\s+)?bit|a\\s+little|a\\s+lot|more))?$", RegexOption.IGNORE_CASE)
    private val page = Regex("^(?:scroll\\s+|go\\s+|move\\s+)?(?:page\\s+(up|down)|(up|down)\\s+a\\s+page)$", RegexOption.IGNORE_CASE)
    private val typeCmd = Regex("^type\\s+(.+)$", RegexOption.IGNORE_CASE)

    private val simple: List<Pair<Regex, String>> = listOf(
        Regex("^(?:go\\s+)?back$|^press\\s+back$|^navigate\\s+back$", RegexOption.IGNORE_CASE) to "press back",
        Regex("^(?:go\\s+(?:to\\s+)?(?:the\\s+)?)?home(?:\\s+screen)?$|^press\\s+home$", RegexOption.IGNORE_CASE) to "press home",
        Regex("^(?:show\\s+|open\\s+)?(?:the\\s+)?(?:recent\\s+apps|recents|app\\s+switcher|overview)$", RegexOption.IGNORE_CASE) to "press recents",
        Regex("^(?:show\\s+|open\\s+|pull\\s+down\\s+)?(?:the\\s+)?notifications?(?:\\s+(?:shade|panel|drawer))?$", RegexOption.IGNORE_CASE) to "press notifications",
        Regex("^(?:show\\s+|open\\s+)?(?:the\\s+)?quick\\s+settings$", RegexOption.IGNORE_CASE) to "press settings",
        Regex("^lock(?:\\s+the)?\\s+(?:screen|phone)$", RegexOption.IGNORE_CASE) to "press lock",
    )

    private fun quote(text: String): String =
        "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

    /** Returns command lines for [text] on a [width]x[height] screen, or null when it must go to the model. */
    fun match(text: String, width: Int, height: Int): List<String>? {
        var t = text.trim().replace(Regex("\\s+"), " ")
        t = polite.replace(t, "").trim()
        t = politeSuffix.replace(t, "").trim().trimEnd('.', '!')
        if (t.isEmpty()) return null
        simple.firstOrNull { it.first.matches(t) }?.let { return listOf(it.second) }

        scroll.matchEntire(t)?.let { m ->
            val dir = m.groupValues[1].lowercase()
            val n = m.groupValues[2].toIntOrNull()
            val word = m.groupValues[3].lowercase()
            val notches = when {
                n != null -> n.coerceIn(1, MAX_NOTCHES)
                word.contains("lot") -> 6
                word.isNotEmpty() -> 1
                else -> DEFAULT_NOTCHES
            }
            val dy = notches * NOTCH_PX * (if (dir == "down") 1 else -1)
            return listOf("scroll ${width / 2} ${height / 2} 0 $dy")
        }
        page.matchEntire(t)?.let { m ->
            val dir = (m.groupValues[1].ifEmpty { m.groupValues[2] }).lowercase()
            val dy = (height * 0.7).toInt() * (if (dir == "down") 1 else -1)
            return listOf("scroll ${width / 2} ${height / 2} 0 $dy")
        }
        if (t.lowercase().startsWith("open ")) {
            var name = t.substring(5).trim()
            name = article.replace(name, "").trim()
            name = name.removeSuffix(" app").trim()
            if (name.isNotEmpty() && name.length <= MAX_OPEN_CHARS && openName.matches(name) && !tasky.containsMatchIn(name)) {
                return listOf("open ${quote(name)}")
            }
            if (Regex("^https?://\\S+$").matches(name)) return listOf("open ${quote(name)}")
            return null
        }
        typeCmd.matchEntire(t)?.let { m ->
            val body = m.groupValues[1].trim().removeSurrounding("\"")
            if (body.isNotEmpty() && body.length <= 300 && !body.contains(" and then ", ignoreCase = true)) {
                return listOf("type ${quote(body)}")
            }
        }
        return null
    }
}
