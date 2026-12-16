package dev.freefall.mobile.provider

import dev.freefall.mobile.core.Redact
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Minimal HTTP/1.1 server on a plain ServerSocket (the JDK httpserver module is not on the Android unit-test classpath). */
class MiniServer(private val handler: (path: String, headers: Map<String, String>, body: String) -> Reply) {
    data class Reply(val status: Int, val contentType: String, val body: String)

    private val socket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort
    @Volatile private var running = true

    init {
        thread(isDaemon = true) {
            while (running) {
                val c = try { socket.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { serve(c) }
            }
        }
    }

    private fun serve(c: Socket) {
        c.use {
            val inp = BufferedInputStream(c.getInputStream())
            fun line(): String {
                val sb = StringBuilder()
                while (true) {
                    val b = inp.read()
                    if (b < 0 || b == '\n'.code) break
                    if (b != '\r'.code) sb.append(b.toChar())
                }
                return sb.toString()
            }
            val request = line()
            val path = request.split(" ").getOrElse(1) { "/" }
            val headers = HashMap<String, String>()
            while (true) {
                val l = line()
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val len = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (len > 0) String(inp.readNBytes(len), Charsets.UTF_8) else ""
            val r = handler(path, headers, body)
            val bytes = r.body.toByteArray()
            val out = c.getOutputStream()
            out.write("HTTP/1.1 ${r.status} X\r\nContent-Type: ${r.contentType}\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(bytes)
            out.flush()
        }
    }

    fun stop() {
        running = false
        socket.close()
    }
}

class ProviderHttpTest {
    private lateinit var server: MiniServer
    private val chatCalls = AtomicInteger()
    private var chat: (Int) -> MiniServer.Reply = { MiniServer.Reply(500, "text/plain", "") }
    @Volatile private var lastAuth: String? = null
    @Volatile private var lastBody: String = ""

    private val base get() = "http://127.0.0.1:${server.port}/v1"

    private val modelsJson = """{"data":[{"id":"m-1","created":1},{"id":"m-2","created":2,"architecture":{"input_modalities":["text","image"]}}]}"""

    @Before fun setUp() {
        server = MiniServer { path, headers, body ->
            lastAuth = headers["authorization"]
            when {
                path.endsWith("/models") -> MiniServer.Reply(200, "application/json", modelsJson)
                path.endsWith("/chat/completions") -> { lastBody = body; chat(chatCalls.incrementAndGet()) }
                else -> MiniServer.Reply(404, "text/plain", "nope")
            }
        }
    }

    @After fun tearDown() = server.stop()

    private fun sse(vararg chunks: String): MiniServer.Reply {
        val sb = StringBuilder()
        for (c in chunks) {
            val esc = c.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
            sb.append("data: {\"choices\":[{\"delta\":{\"content\":\"$esc\"}}]}\n\n")
        }
        sb.append("data: [DONE]\n\n")
        return MiniServer.Reply(200, "text/event-stream", sb.toString())
    }

    private fun provider(key: String = "test-key-123456") = OpenAiCompatibleProvider(ProviderConfig("$base/", key))

    private class Collect : StreamListener {
        val parts = ArrayList<String>()
        var sent = false
        var headers = false
        override fun onRequestSent() { sent = true }
        override fun onHeaders() { headers = true }
        override fun onDelta(text: String) { parts += text }
    }

    private fun msgs() = listOf(ChatMessage("user", "x"))

    @Test fun listsModelsWithBearerAuthAndDetectsVision() {
        val models = provider().listModels()
        assertEquals("Bearer test-key-123456", lastAuth)
        assertEquals(2, models.size)
        assertTrue(models.first { it.id == "m-2" }.vision)
        assertEquals("m-2", ModelCatalog.pickLatest(models)!!.id)
    }

    @Test fun streamsSseDeltasInOrder() {
        chat = { sse("click ", "#1\n", "done \"ok\"") }
        val c = Collect()
        val full = provider().streamChat("m-2", listOf(ChatMessage("system", "s"), ChatMessage("user", "hi", "data:image/jpeg;base64,AAAA")), 100, c, CancelToken())
        assertEquals("click #1\ndone \"ok\"", full)
        assertEquals(listOf("click ", "#1\n", "done \"ok\""), c.parts)
        assertTrue(c.sent && c.headers)
        assertTrue(lastBody.contains("\"stream\":true"))
        assertTrue(lastBody.contains("image_url"))
        assertTrue(lastBody.contains("\"model\":\"m-2\""))
    }

    @Test fun nonStreamingJsonReplyIsAccepted() {
        chat = { MiniServer.Reply(200, "application/json", """{"choices":[{"message":{"content":"press home"}}]}""") }
        assertEquals("press home", provider().streamChat("m", msgs(), 10, Collect(), CancelToken()))
    }

    @Test fun silentRetryThenSuccess() {
        chat = { n -> if (n < 3) MiniServer.Reply(429, "text/plain", "slow down") else sse("wait 1") }
        val retries = ArrayList<Int>()
        val p = ResilientProvider(provider(), RetryPolicy(3, 1, 2), sleeper = { }, onRetry = { a, _, _ -> retries += a })
        assertEquals("wait 1", p.streamChat("m", msgs(), 10, Collect(), CancelToken()))
        assertEquals(3, chatCalls.get())
        assertEquals(listOf(1, 2), retries)
    }

    @Test fun retriesExhaustedGivesClearError() {
        chat = { MiniServer.Reply(503, "text/plain", "down") }
        val p = ResilientProvider(provider(), RetryPolicy(2, 1, 2), sleeper = { })
        try {
            p.streamChat("m", msgs(), 10, Collect(), CancelToken())
            fail("expected failure")
        } catch (e: ProviderException) {
            assertEquals(ErrorKind.SERVER, e.kind)
            assertEquals(3, chatCalls.get())
            assertTrue(e.userMessage().contains("503"))
        }
    }

    @Test fun authErrorsAreNotRetriedAndKeyIsNotLeaked() {
        chat = { MiniServer.Reply(401, "application/json", """{"error":{"message":"bad key test-key-123456 Bearer test-key-123456"}}""") }
        Redact.register("test-key-123456")
        try {
            ResilientProvider(provider(), RetryPolicy(3, 1, 2), sleeper = { }).streamChat("m", msgs(), 10, Collect(), CancelToken())
            fail("expected failure")
        } catch (e: ProviderException) {
            assertEquals(ErrorKind.AUTH, e.kind)
            assertEquals(1, chatCalls.get())
            assertFalse(e.userMessage().contains("test-key-123456"))
            assertFalse((e.message ?: "").contains("test-key-123456"))
        } finally {
            Redact.clearRegistered()
        }
    }

    @Test fun paymentRequiredIsClear() {
        chat = { MiniServer.Reply(402, "text/plain", "") }
        try {
            provider().streamChat("m", msgs(), 10, Collect(), CancelToken())
            fail()
        } catch (e: ProviderException) {
            assertEquals(ErrorKind.PAYMENT, e.kind)
            assertTrue(e.userMessage().contains("credit"))
        }
    }

    @Test fun midStreamFailureIsNotReplayed() {
        // Once any text was delivered a retry would replay executed commands, so it must not happen.
        var calls = 0
        val failing = object : LlmProvider {
            override fun listModels(cancel: CancelToken) = emptyList<ModelInfo>()
            override fun streamChat(model: String, messages: List<ChatMessage>, maxTokens: Int, listener: StreamListener, cancel: CancelToken): String {
                calls++
                listener.onDelta("click 1 1\n")
                throw ProviderException(ErrorKind.NETWORK, "connection reset")
            }
        }
        try {
            ResilientProvider(failing, RetryPolicy(3, 1, 2), sleeper = { }).streamChat("m", msgs(), 10, Collect(), CancelToken())
            fail()
        } catch (e: ProviderException) {
            assertEquals(1, calls)
        }
    }

    @Test fun missingConfigIsAConfigError() {
        try {
            OpenAiCompatibleProvider(ProviderConfig("", "")).listModels()
            fail()
        } catch (e: ProviderException) {
            assertEquals(ErrorKind.CONFIG, e.kind)
        }
    }

    @Test fun normalizesBaseUrl() {
        assertEquals("https://x.example/v1", OpenAiCompatibleProvider.normalizeBaseUrl("  x.example/v1/ "))
        assertEquals("http://10.0.0.2:8000/v1", OpenAiCompatibleProvider.normalizeBaseUrl("http://10.0.0.2:8000/v1//"))
    }
}
