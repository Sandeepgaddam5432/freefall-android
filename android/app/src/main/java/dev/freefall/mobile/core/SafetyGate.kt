package dev.freefall.mobile.core

/** How the agent acts. Port of Freefall's dry-run / live / guide input modes. */
enum class Mode(val label: String) {
    DRY_RUN("Dry-run"),
    LIVE("Live"),
    GUIDE("Guide");

    companion object {
        fun parse(s: String?): Mode = values().firstOrNull { it.name == s } ?: DRY_RUN
    }
}

sealed class Verdict {
    object Allow : Verdict()

    /** [hard] confirmations are asked even when the user turned confirmations off. */
    data class Confirm(val reason: String, val hard: Boolean = false) : Verdict()
    data class Deny(val reason: String) : Verdict()
}

/** What an action would land on, resolved from the accessibility element table (never from the model). */
data class TargetInfo(
    val label: String? = null,
    val role: String? = null,
    val hint: String? = null,
    val isPassword: Boolean = false,
    val isEditable: Boolean = false,
    val packageName: String? = null,
)

/**
 * Safety gate: allow / confirm / deny every command before it runs (port of `safety/gate.py`).
 *
 * Order of checks:
 *  1. Hard deny rules: dangerous shell text typed anywhere (Termux, ADB-over-keyboard...), links with
 *     non-web schemes (intent:, file:, javascript:...).
 *  2. Always-confirm rules: typed text with a line break (presses Return mid-text, can send a message),
 *     typing into a password field, Enter in a message-like field.
 *  3. Floor: the target element's own label is a risky word (Send, Delete, Pay, Buy, Submit, Uninstall...)
 *     in English, Hindi or Telugu -> ask, unless the label backs out (Cancel).
 *
 * With [confirmationsEnabled]=false every non-hard Confirm becomes Allow; Deny rules and hard confirms
 * (uninstall, wipe, factory reset, changing this app's own permissions) still apply.
 */
class SafetyGate(var confirmationsEnabled: Boolean = true) {

    fun assess(cmd: Command, target: TargetInfo?, mode: Mode): Verdict {
        if (mode == Mode.GUIDE && cmd.mutating) {
            return Verdict.Deny("Guide mode never acts. Switch to Live mode if you want Freefall to do it.")
        }
        val v = assessRaw(cmd, target)
        return if (v is Verdict.Confirm && !v.hard && !confirmationsEnabled) Verdict.Allow else v
    }

    private fun assessRaw(cmd: Command, target: TargetInfo?): Verdict {
        when (cmd) {
            is Command.TypeText -> typed(cmd.text, target)?.let { return it }
            is Command.ElType -> typed(cmd.text, target)?.let { return it }
            is Command.Open -> openCheck(cmd.target)?.let { return it }
            else -> Unit
        }
        if (cmd is Command.Press && cmd.key == SystemKey.ENTER) {
            val label = listOfNotNull(target?.label, target?.hint).joinToString(" ")
            if (isRisky(label) != null || MESSAGE_FIELD.containsMatchIn(label)) {
                return Verdict.Confirm("Pressing Enter in \"${label.trim().take(40)}\" may send or submit")
            }
        }
        if (cmd is Command.Tap || cmd is Command.ElPress || cmd is Command.ElType) {
            val label = target?.label.orEmpty()
            if (target != null && label.isNotBlank()) {
                val pkgSettings = target.packageName == "com.android.settings" || target.packageName?.contains("packageinstaller") == true
                if (pkgSettings && label.contains("freefall", ignoreCase = true)) {
                    return Verdict.Confirm("Changes Freefall's own access or permissions (\"${label.take(40)}\")", hard = true)
                }
                isHardRisky(label)?.let { return Verdict.Confirm("\"${label.take(40)}\" is destructive ($it)", hard = true) }
                if (cmd !is Command.ElType || target.isEditable.not()) {
                    isRisky(label)?.let { return Verdict.Confirm("\"${label.take(40)}\" looks like it will $it") }
                }
            }
        }
        return Verdict.Allow
    }

    private fun typed(text: String, target: TargetInfo?): Verdict? {
        val norm = normalizeForDeny(text)
        if (DENY_TEXT.any { it.containsMatchIn(norm) }) {
            return Verdict.Deny("Typed text looks like a dangerous shell command")
        }
        if (target?.isPassword == true) {
            return Verdict.Confirm("Types into a password field", hard = true)
        }
        if (text.any { it in LINE_BREAKS }) {
            return Verdict.Confirm("Typed text has a line break, which presses Enter and can send a message")
        }
        return null
    }

    private fun openCheck(target: String): Verdict? {
        val t = target.trim()
        val scheme = SCHEME.find(t)?.groupValues?.get(1)?.lowercase()
        if (scheme != null && scheme !in ALLOWED_SCHEMES) {
            return Verdict.Deny("Links with scheme \"$scheme:\" are not allowed (only http, https, mailto, tel, sms)")
        }
        return null
    }

    companion object {
        val LINE_BREAKS = "\n\r\u000B\u000C\u0085\u2028\u2029".toSet()
        val ALLOWED_SCHEMES = setOf("http", "https", "mailto", "tel", "sms", "smsto", "geo")
        private val SCHEME = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")
        private val MESSAGE_FIELD = Regex("message|chat|reply|comment|compose|write a|post|tweet|\u0c38\u0c02\u0c26\u0c47\u0c36\u0c02|\u0938\u0902\u0926\u0947\u0936", RegexOption.IGNORE_CASE)

        private val CANCELISH = Regex("^(cancel|close|back|no|not now|dismiss|later|skip|never mind|don'?t \\w+|no thanks|\u0c30\u0c26\u0c4d\u0c26\u0c41|\u0930\u0926\u094d\u0926 \u0915\u0930\u0947\u0902)$", RegexOption.IGNORE_CASE)

        /** Risk words and what the action does. Latin words match on word boundaries, other scripts as substrings. */
        private val RISKY: List<Pair<Regex, String>> = listOf(
            Regex("\\b(send|reply|forward)\\b", RegexOption.IGNORE_CASE) to "send something",
            Regex("\\b(delete|remove|erase|discard|trash)\\b", RegexOption.IGNORE_CASE) to "delete something",
            Regex("\\b(pay|buy|purchase|order|checkout|check out|place order|donate|tip|subscribe|upgrade|top up|recharge)\\b", RegexOption.IGNORE_CASE) to "spend money",
            Regex("\\b(transfer|withdraw|send money)\\b", RegexOption.IGNORE_CASE) to "move money",
            Regex("\\b(submit|post|publish|tweet|share|confirm|apply|sign up|register)\\b", RegexOption.IGNORE_CASE) to "submit or publish something",
            Regex("\\b(call|dial)\\b", RegexOption.IGNORE_CASE) to "place a call",
            Regex("\\b(install|update all)\\b", RegexOption.IGNORE_CASE) to "install software",
            Regex("\\b(log ?out|sign ?out|disable|turn off)\\b", RegexOption.IGNORE_CASE) to "change an account or setting",
            Regex("\u0c2a\u0c02\u0c2a\u0c02\u0c21\u0c3f|\u0c24\u0c4a\u0c32\u0c17\u0c3f\u0c02\u0c1a\u0c41|\u0c1a\u0c46\u0c32\u0c4d\u0c32\u0c3f\u0c02\u0c1a\u0c41|\u0c15\u0c4a\u0c28\u0c02\u0c21\u0c3f") to "send, delete or pay",
            Regex("\u092d\u0947\u091c\u0947\u0902|\u0939\u091f\u093e\u090f\u0902|\u092d\u0941\u0917\u0924\u093e\u0928|\u0916\u0930\u0940\u0926\u0947\u0902") to "send, delete or pay",
        )
        private val HARD_RISKY: List<Pair<Regex, String>> = listOf(
            Regex("\\b(uninstall|factory reset|reset phone|wipe|erase all|format|delete account|clear data|clear storage)\\b", RegexOption.IGNORE_CASE) to "cannot be undone",
        )

        fun isRisky(label: String): String? {
            val l = label.trim()
            if (l.isEmpty() || CANCELISH.matches(l)) return null
            return RISKY.firstOrNull { it.first.containsMatchIn(l) }?.second
        }

        fun isHardRisky(label: String): String? {
            val l = label.trim()
            if (l.isEmpty() || CANCELISH.matches(l)) return null
            return HARD_RISKY.firstOrNull { it.first.containsMatchIn(l) }?.second
        }

        fun normalizeForDeny(text: String): String =
            text.replace(Regex("\\\\\\r?\\n"), "").replace(Regex("\\s+"), " ")

        private val SHELL = "(?:(?:ba|z|da|k|a|c|tc|mk|ya)?sh|fish)\\b"
        val DENY_TEXT: List<Regex> = listOf(
            Regex("\\b(?:curl|wget)\\b[^|;&]*\\|\\s*(?:sudo\\s+)?(?:env\\s+)?$SHELL", RegexOption.IGNORE_CASE),
            Regex("\\b(?:ba|z|da|k)?sh\\s+-c\\s+[\"']?\\$\\(\\s*(?:curl|wget)", RegexOption.IGNORE_CASE),
            Regex("\\brm\\s+-[a-z]*[rf][a-z]*\\s+(?:--no-preserve-root\\s+)?(?:/|~|\\\$HOME|\\*|/sdcard|/storage)(?:\\s|$)", RegexOption.IGNORE_CASE),
            Regex("\\bsudo\\b", RegexOption.IGNORE_CASE),
            Regex("\\bsu\\s+(?:-c|root)\\b", RegexOption.IGNORE_CASE),
            Regex("\\bmkfs(?:\\.\\w+)?\\b", RegexOption.IGNORE_CASE),
            Regex("\\bdd\\s+if=", RegexOption.IGNORE_CASE),
            Regex(":\\(\\)\\s*\\{\\s*:\\|:&?\\s*\\}\\s*;\\s*:"),
            Regex("\\bchmod\\s+-R\\s+0?777\\s+/", RegexOption.IGNORE_CASE),
            Regex(">\\s*/dev/(?:sd|mmcblk|block)", RegexOption.IGNORE_CASE),
            Regex("\\bpm\\s+(?:uninstall|clear|disable)\\b", RegexOption.IGNORE_CASE),
            Regex("\\bsettings\\s+put\\s+(?:secure|global)\\b", RegexOption.IGNORE_CASE),
            Regex("\\bwipe\\s+data\\b|\\bfactory[_ ]reset\\b", RegexOption.IGNORE_CASE),
        )
    }
}

/**
 * Emergency stop: pressing Volume-Down twice within [windowS] seconds stops everything.
 * Direct port of `safety/killswitch.py` (Esc twice), adapted to the key every phone has.
 */
class KillSwitch(private val windowS: Double = 1.0) {
    private var lastPress: Double? = null

    @Volatile
    var reason: String? = null
        private set

    @Volatile
    var stopped: Boolean = false
        private set

    /** Feed a key-down at time [t] (seconds). True if this press triggers the stop. */
    @Synchronized
    fun onKeyDown(t: Double): Boolean {
        val last = lastPress
        if (last != null && t - last in 0.0..windowS) {
            trigger("Volume-down pressed twice")
            lastPress = null
            return true
        }
        lastPress = t
        return false
    }

    @Synchronized
    fun trigger(why: String) {
        if (!stopped) {
            reason = why
            stopped = true
        }
    }

    @Synchronized
    fun reset() {
        stopped = false
        reason = null
        lastPress = null
    }
}
