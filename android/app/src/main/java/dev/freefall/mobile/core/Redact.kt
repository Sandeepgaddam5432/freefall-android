package dev.freefall.mobile.core

import java.util.concurrent.CopyOnWriteArraySet

/**
 * Scrubs credentials from text before it is shown or logged (port of `redact.py`).
 * Gateways sometimes echo the request in an error: `Authorization: Bearer ...`, `?key=...`, or the raw key.
 * Every secret registered with [register] plus common token shapes is replaced by [MARK].
 */
object Redact {
    const val MARK = "[redacted]"
    private const val MIN_SECRET_LEN = 8
    private const val MAX_SCAN = 64 * 1024
    private val secrets = CopyOnWriteArraySet<String>()

    private val patterns: List<Pair<Regex, String>> = listOf(
        Regex("\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=\\-]{6,}", RegexOption.IGNORE_CASE) to "$1 $MARK",
        Regex("(authorization\"?\\s*[:=]\\s*\"?(?:Token|ApiKey|API-Key|OAuth)\\s+)[^\\s\"',;&}]{6,}", RegexOption.IGNORE_CASE) to "$1$MARK",
        Regex("([?&](?:key|api_key|apikey|token|access_token)=)[^&\\s\"']+", RegexOption.IGNORE_CASE) to "$1$MARK",
        Regex("\\b(?:sk|pk|rk)-[A-Za-z0-9_\\-]{16,}") to MARK,
        Regex("\\b(?:capy|cap|captus|ak|key)_[A-Za-z0-9_\\-]{16,}") to MARK,
        Regex("(\"(?:api_?key|token|secret|password)\"\\s*:\\s*\")[^\"]+(\")", RegexOption.IGNORE_CASE) to "$1$MARK$2",
    )

    fun register(secret: String?) {
        val s = secret?.trim().orEmpty()
        if (s.length >= MIN_SECRET_LEN) secrets.add(s)
    }

    fun clearRegistered() = secrets.clear()

    fun redact(text: String): String {
        var out = if (text.length > MAX_SCAN) text.substring(0, MAX_SCAN) else text
        for (s in secrets) out = out.replace(s, MARK)
        for ((re, rep) in patterns) out = re.replace(out, rep)
        return out
    }
}
