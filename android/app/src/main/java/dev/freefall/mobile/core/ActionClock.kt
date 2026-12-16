package dev.freefall.mobile.core

/**
 * The six per-action clocks (port of `clock.py`). All values are milliseconds, taken from the monotonic
 * clock ([System.nanoTime]) and stored as nanoseconds in the marks.
 *
 *  observation   screen captured -> request sent (age of the newest frame the model sees)
 *  transport     request sent -> response headers received
 *  inference     response headers -> first token of this command's line
 *  dispatch      line complete -> gesture/action posted (includes safety gate and any confirmation)
 *  app_response  action posted -> first UI change event after it (screen reacted)
 *  feedback      that UI change -> next planner request that includes it
 *
 * `line_ms` (first token of the line -> newline) is recorded as well.
 */
object Clocks {
    val NAMES = listOf("observation", "transport", "inference", "dispatch", "app_response", "feedback")

    fun ms(fromNs: Long?, toNs: Long?): Double? {
        if (fromNs == null || toNs == null) return null
        return Math.round((toNs - fromNs) / 100_000.0) / 10.0
    }
}

class ActionTiming(val turn: Int, val index: Int, val command: String) {
    var frameNs: Long? = null
    var requestNs: Long? = null
    var headersNs: Long? = null
    var lineStartNs: Long? = null
    var lineDoneNs: Long? = null
    var dispatchedNs: Long? = null
    var appResponseNs: Long? = null
    var feedbackNs: Long? = null

    fun clocks(): Map<String, Double?> {
        val headers = headersNs ?: requestNs
        return linkedMapOf(
            "observation" to Clocks.ms(frameNs, requestNs),
            "transport" to Clocks.ms(requestNs, headersNs),
            "inference" to Clocks.ms(headers, lineStartNs),
            "dispatch" to Clocks.ms(lineDoneNs, dispatchedNs),
            "app_response" to Clocks.ms(dispatchedNs, appResponseNs),
            "feedback" to Clocks.ms(appResponseNs, feedbackNs),
        )
    }

    fun lineMs(): Double? = Clocks.ms(lineStartNs, lineDoneNs)
}
