package dev.freefall.mobile.provider

import dev.freefall.mobile.core.Redact
import java.io.Closeable

data class ChatMessage(val role: String, val text: String, val imageDataUrl: String? = null)

/** Cooperative cancellation that can also tear down a live HTTP connection. */
class CancelToken {
    @Volatile
    var cancelled: Boolean = false
        private set

    @Volatile
    private var closeable: Closeable? = null

    fun cancel() {
        cancelled = true
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
    }

    fun attach(c: Closeable?) {
        closeable = c
        if (cancelled) {
            try {
                c?.close()
            } catch (_: Exception) {
            }
        }
    }
}

/** Callbacks for one streamed chat call. [onHeaders] / first [onDelta] feed the transport + inference clocks. */
interface StreamListener {
    fun onRequestSent() {}
    fun onHeaders() {}
    fun onDelta(text: String)
}

enum class ErrorKind(val retryable: Boolean) {
    CONFIG(false), AUTH(false), PAYMENT(false), NOT_FOUND(false), BAD_REQUEST(false),
    RATE_LIMIT(true), SERVER(true), NETWORK(true), PROTOCOL(true), CANCELLED(false)
}

class ProviderException(val kind: ErrorKind, message: String, val status: Int? = null, cause: Throwable? = null) :
    Exception(Redact.redact(message), cause) {

    /** One plain sentence for the user. */
    fun userMessage(): String = when (kind) {
        ErrorKind.CONFIG -> message ?: "Provider is not configured. Open Settings and add the base URL and API key."
        ErrorKind.AUTH -> "The provider rejected the API key (HTTP ${status ?: 401}). Check the key in Settings."
        ErrorKind.PAYMENT -> "The provider says the account is out of credit (HTTP ${status ?: 402}). Top up and try again."
        ErrorKind.NOT_FOUND -> "Endpoint or model not found (HTTP ${status ?: 404}). Check the base URL and pick a model that exists. ${message.orEmpty()}".trim()
        ErrorKind.BAD_REQUEST -> "The provider refused the request (HTTP ${status ?: 400}): ${message.orEmpty()}".trim()
        ErrorKind.RATE_LIMIT -> "Rate limited by the provider (HTTP 429). Wait a bit and try again."
        ErrorKind.SERVER -> "The provider had a server error (HTTP ${status ?: 500}): ${message.orEmpty()}".trim()
        ErrorKind.NETWORK -> "Could not reach the provider: ${message.orEmpty()}. Check your connection and the base URL."
        ErrorKind.PROTOCOL -> "The provider sent a reply Freefall could not read: ${message.orEmpty()}".trim()
        ErrorKind.CANCELLED -> "Cancelled."
    }
}

data class ProviderConfig(
    val baseUrl: String,
    val apiKey: String,
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 60_000,
)

interface LlmProvider {
    fun listModels(cancel: CancelToken = CancelToken()): List<ModelInfo>

    /** Streams a reply; throws [ProviderException]. Returns the full text. */
    fun streamChat(
        model: String,
        messages: List<ChatMessage>,
        maxTokens: Int,
        listener: StreamListener,
        cancel: CancelToken,
    ): String
}
