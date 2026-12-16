package dev.freefall.mobile.provider

import dev.freefall.mobile.core.Redact

data class RetryPolicy(
    val maxRetries: Int = 3,
    val baseDelayMs: Long = 400,
    val maxDelayMs: Long = 4_000,
)

/**
 * Silent retry with short exponential backoff around any [LlmProvider]. Only retryable failures
 * (network, 429, 5xx, malformed reply) are retried, and a stream is only retried when NOTHING has been
 * delivered yet, so a half-streamed command list is never replayed. After the last attempt the original
 * [ProviderException] propagates and the UI shows [ProviderException.userMessage].
 */
class ResilientProvider(
    private val inner: LlmProvider,
    private val policy: RetryPolicy = RetryPolicy(),
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val onRetry: (attempt: Int, error: ProviderException, delayMs: Long) -> Unit = { _, _, _ -> },
) : LlmProvider {

    override fun listModels(cancel: CancelToken): List<ModelInfo> =
        withRetry(cancel) { inner.listModels(cancel) }

    override fun streamChat(
        model: String,
        messages: List<ChatMessage>,
        maxTokens: Int,
        listener: StreamListener,
        cancel: CancelToken,
    ): String {
        var delivered = false
        val tracking = object : StreamListener {
            override fun onRequestSent() = listener.onRequestSent()
            override fun onHeaders() = listener.onHeaders()
            override fun onDelta(text: String) {
                delivered = true
                listener.onDelta(text)
            }
        }
        return withRetry(cancel, canRetry = { !delivered }) {
            inner.streamChat(model, messages, maxTokens, tracking, cancel)
        }
    }

    private fun <T> withRetry(cancel: CancelToken, canRetry: () -> Boolean = { true }, block: () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: ProviderException) {
                if (cancel.cancelled) throw ProviderException(ErrorKind.CANCELLED, "cancelled")
                if (!e.kind.retryable || attempt >= policy.maxRetries || !canRetry()) throw e
                val delay = minOf(policy.maxDelayMs, policy.baseDelayMs shl attempt)
                attempt++
                onRetry(attempt, e, delay)
                sleepInterruptibly(delay, cancel)
                if (cancel.cancelled) throw ProviderException(ErrorKind.CANCELLED, "cancelled")
            }
        }
    }

    private fun sleepInterruptibly(ms: Long, cancel: CancelToken) {
        var left = ms
        while (left > 0 && !cancel.cancelled) {
            val step = minOf(left, 100L)
            sleeper(step)
            left -= step
        }
    }

    companion object {
        fun describe(e: ProviderException): String = Redact.redact(e.userMessage())
    }
}
