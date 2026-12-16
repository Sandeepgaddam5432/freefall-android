package dev.freefall.mobile.provider

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * OpenAI-compatible Chat Completions client (`GET {base}/models`, `POST {base}/chat/completions`, SSE
 * streaming). Port of Freefall's `providers/openai_compatible.py`. Pure `java.net`: no SDK, no dependencies.
 * Base URL, key and model id are always supplied by the caller (settings); nothing is hard-coded.
 */
class OpenAiCompatibleProvider(private val config: ProviderConfig) : LlmProvider {

    private val base: String = normalizeBaseUrl(config.baseUrl)

    override fun listModels(cancel: CancelToken): List<ModelInfo> {
        val conn = open("$base/models", "GET", cancel)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw httpError(code, readBody(conn.errorStream))
            val body = readBody(conn.inputStream)
            return try {
                ModelCatalog.parse(body)
            } catch (e: JSONException) {
                throw ProviderException(ErrorKind.PROTOCOL, "GET /models did not return JSON (is the base URL correct? it should end in /v1)", cause = e)
            }
        } catch (e: IOException) {
            throw mapIo(e, cancel)
        } finally {
            conn.disconnect()
        }
    }

    override fun streamChat(
        model: String,
        messages: List<ChatMessage>,
        maxTokens: Int,
        listener: StreamListener,
        cancel: CancelToken,
    ): String {
        if (model.isBlank()) throw ProviderException(ErrorKind.CONFIG, "No model selected. Fetch models in Settings and pick one.")
        val payload = buildPayload(model, messages, maxTokens)
        val conn = open("$base/chat/completions", "POST", cancel)
        try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "text/event-stream, application/json")
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            listener.onRequestSent()
            val code = conn.responseCode
            listener.onHeaders()
            if (code !in 200..299) throw httpError(code, readBody(conn.errorStream))
            val type = (conn.contentType ?: "").lowercase()
            return if (type.contains("json") && !type.contains("event-stream")) {
                val text = parseFullResponse(readBody(conn.inputStream))
                if (text.isNotEmpty()) listener.onDelta(text)
                text
            } else {
                readSse(conn, listener, cancel)
            }
        } catch (e: IOException) {
            throw mapIo(e, cancel)
        } finally {
            conn.disconnect()
        }
    }

    private fun readSse(conn: HttpURLConnection, listener: StreamListener, cancel: CancelToken): String {
        val full = StringBuilder()
        BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
            while (true) {
                if (cancel.cancelled) throw ProviderException(ErrorKind.CANCELLED, "cancelled")
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data.isEmpty()) continue
                if (data == "[DONE]") break
                val obj = try {
                    JSONObject(data)
                } catch (_: JSONException) {
                    continue
                }
                obj.optJSONObject("error")?.let { err ->
                    throw ProviderException(ErrorKind.SERVER, err.optString("message", err.toString()))
                }
                val choices = obj.optJSONArray("choices") ?: continue
                if (choices.length() == 0) continue
                val delta = choices.optJSONObject(0)?.optJSONObject("delta") ?: continue
                val piece = delta.opt("content")
                val text = when (piece) {
                    is String -> piece
                    is JSONArray -> (0 until piece.length()).joinToString("") { piece.optJSONObject(it)?.optString("text").orEmpty() }
                    else -> ""
                }
                if (text.isNotEmpty()) {
                    full.append(text)
                    listener.onDelta(text)
                }
            }
        }
        return full.toString()
    }

    private fun open(url: String, method: String, cancel: CancelToken): HttpURLConnection {
        if (base.isBlank()) throw ProviderException(ErrorKind.CONFIG, "Base URL is empty. Open Settings and enter the provider base URL.")
        if (config.apiKey.isBlank()) throw ProviderException(ErrorKind.CONFIG, "API key is empty. Open Settings and enter your key.")
        val conn = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw ProviderException(ErrorKind.CONFIG, "Invalid base URL \"$base\"", cause = e)
        }
        conn.requestMethod = method
        conn.connectTimeout = config.connectTimeoutMs
        conn.readTimeout = config.readTimeoutMs
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
        conn.setRequestProperty("User-Agent", "freefall-android/0.1")
        cancel.attach(java.io.Closeable { conn.disconnect() })
        return conn
    }

    private fun readBody(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        return stream.bufferedReader(Charsets.UTF_8).use { r ->
            val buf = CharArray(4096)
            val sb = StringBuilder()
            while (sb.length < 200_000) {
                val n = r.read(buf)
                if (n < 0) break
                sb.append(buf, 0, n)
            }
            sb.toString()
        }
    }

    private fun parseFullResponse(body: String): String {
        try {
            val o = JSONObject(body)
            o.optJSONObject("error")?.let { throw ProviderException(ErrorKind.SERVER, it.optString("message", it.toString())) }
            val msg = o.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            val c = msg.opt("content")
            return when (c) {
                is String -> c
                is JSONArray -> (0 until c.length()).joinToString("") { c.optJSONObject(it)?.optString("text").orEmpty() }
                else -> ""
            }
        } catch (e: JSONException) {
            throw ProviderException(ErrorKind.PROTOCOL, "no choices[0].message.content in reply", cause = e)
        }
    }

    private fun httpError(code: Int, body: String): ProviderException {
        val detail = try {
            val o = JSONObject(body)
            val err = o.opt("error")
            when (err) {
                is JSONObject -> err.optString("message", body)
                is String -> err
                else -> o.optString("message", body)
            }
        } catch (_: JSONException) {
            body
        }.take(300)
        val kind = when (code) {
            401, 403 -> ErrorKind.AUTH
            402 -> ErrorKind.PAYMENT
            404 -> ErrorKind.NOT_FOUND
            408, 409, 425, 429 -> ErrorKind.RATE_LIMIT
            in 500..599 -> ErrorKind.SERVER
            else -> ErrorKind.BAD_REQUEST
        }
        return ProviderException(kind, detail, status = code)
    }

    private fun mapIo(e: IOException, cancel: CancelToken): ProviderException {
        if (cancel.cancelled) return ProviderException(ErrorKind.CANCELLED, "cancelled", cause = e)
        val why = when (e) {
            is UnknownHostException -> "unknown host ${e.message}"
            is SocketTimeoutException -> "timed out"
            is SSLException -> "TLS error: ${e.message}"
            else -> e.message ?: e.javaClass.simpleName
        }
        return ProviderException(ErrorKind.NETWORK, why, cause = e)
    }

    companion object {
        /** Trims, adds https:// when no scheme is given, drops trailing slashes. */
        fun normalizeBaseUrl(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty()) return ""
            if (!s.contains("://")) s = "https://$s"
            return s.trimEnd('/')
        }

        fun buildPayload(model: String, messages: List<ChatMessage>, maxTokens: Int): JSONObject {
            val arr = JSONArray()
            for (m in messages) {
                val o = JSONObject().put("role", m.role)
                if (m.imageDataUrl != null) {
                    val parts = JSONArray()
                        .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", m.imageDataUrl)))
                        .put(JSONObject().put("type", "text").put("text", m.text))
                    o.put("content", parts)
                } else {
                    o.put("content", m.text)
                }
                arr.put(o)
            }
            return JSONObject()
                .put("model", model)
                .put("messages", arr)
                .put("stream", true)
                .put("max_tokens", maxTokens)
                .put("temperature", 0)
        }
    }
}
