package io.github.inquirydev.host

import com.sun.net.httpserver.HttpServer
import io.github.inquirydev.Inquiry
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plain-JVM Anthropic wiring verification (Robolectric shadows HttpURLConnection, which the
 * Anthropic adapter uses). Offline fake endpoint only; NOT live acceptance.
 */
class LiveWiringAnthropicTest {
    @After fun reset() = LiveModelRegistry.reset()

    @Test(timeout = 20_000) fun anthropicLiveWiringThroughInquiryWithFakeEndpoint() = runBlocking {
        FakeServer().use { server ->
            server.enqueueRaw("text/event-stream", anthropicTextResponse("2026-12-07 review sketches 2026-12-13 confirm delivery"))
            var credentialCalls = 0
            LiveModelRegistry.configure(
                anthropic = LiveModelConfig("http://127.0.0.1:${server.port}/proxy", "fixture-model"),
                credentialProvider = { credentialCalls++; "fixture-key" },
            )
            val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_ANTHROPIC)
            assertEquals(null, LiveModelRegistry.unavailableReason(selection))
            val inquiry = Inquiry(mapOf(LIVE_ANTHROPIC_MODEL to { LiveModelRegistry.createClient(selection) }))
            Notes().register(inquiry)
            val result = inquiry.submit(TaskRequest(FIND_MEETINGS, selection.modelClientId)).awaitResult()
            assertTrue("result was $result", result is TaskResult.Completed)
            val completed = result as TaskResult.Completed
            assertTrue(completed.text.contains("review sketches"))
            assertTrue(credentialCalls >= 1)
            assertEquals(1, server.requestCount())
            assertEquals("/proxy/v1/messages", server.lastPath())
        }
    }

    @Test(timeout = 20_000) fun anthropicToolUseWiringThroughInquiryWithFakeEndpoint() = runBlocking {
        FakeServer().use { server ->
            server.enqueueRaw("text/event-stream", anthropicToolUseResponse("search_notes", """{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}"""))
            server.enqueueRaw("text/event-stream", anthropicTextResponse("2026-12-07 review sketches 2026-12-13 confirm delivery"))
            LiveModelRegistry.configure(
                anthropic = LiveModelConfig("http://127.0.0.1:${server.port}/proxy", "fixture-model"),
                credentialProvider = { "fixture-key" },
            )
            val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_ANTHROPIC)
            val inquiry = Inquiry(mapOf(LIVE_ANTHROPIC_MODEL to { LiveModelRegistry.createClient(selection) }))
            Notes().register(inquiry)
            val result = inquiry.submit(TaskRequest(FIND_MEETINGS, selection.modelClientId)).awaitResult()
            assertTrue("result was $result", result is TaskResult.Completed)
            assertTrue((result as TaskResult.Completed).text.contains("review sketches"))
            assertEquals(2, server.requestCount())
        }
    }

    private fun anthropicToolUseResponse(name: String, arguments: String): String {
        fun event(type: String, fields: String = "") = "event: $type\ndata: {\"type\":\"$type\"$fields}\n\n"
        val escaped = arguments.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append(event("message_start", ""","message":{"content":[],"usage":{"input_tokens":10,"cache_creation_input_tokens":0,"cache_read_input_tokens":0,"output_tokens":1}}"""))
            append(event("content_block_start", ""","index":0,"content_block":{"type":"tool_use","id":"call-$name","name":"$name","input":{}}"""))
            append(event("content_block_delta", ""","index":0,"delta":{"type":"input_json_delta","partial_json":"$escaped"}"""))
            append(event("content_block_stop", ""","index":0"""))
            append(event("message_delta", ""","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":2}}"""))
            append(event("message_stop"))
        }
    }

    private fun anthropicTextResponse(text: String): String {
        fun event(type: String, fields: String = "") = "event: $type\ndata: {\"type\":\"$type\"$fields}\n\n"
        return buildString {
            append(event("message_start", ""","message":{"content":[],"usage":{"input_tokens":10,"cache_creation_input_tokens":5,"cache_read_input_tokens":3,"output_tokens":1}}"""))
            append(event("content_block_start", ""","index":0,"content_block":{"type":"text","text":""}"""))
            append(event("content_block_delta", ""","index":0,"delta":{"type":"text_delta","text":"$text"}"""))
            append(event("content_block_stop", ""","index":0"""))
            append(event("message_delta", ""","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":7}"""))
            append(event("message_stop"))
        }
    }

    private class FakeServer : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val queue = LinkedBlockingQueue<Pair<String, String>>()
        @Volatile private var count = 0
        @Volatile private var path: String? = null
        val port get() = server.address.port

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    count++
                    path = exchange.requestURI.path
                    exchange.requestBody.bufferedReader().use { it.readText() }
                    val (contentType, body) = checkNotNull(queue.poll()) { "Unexpected request to $path" }
                    val bytes = body.toByteArray()
                    exchange.responseHeaders.set("Content-Type", contentType)
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
            }
            server.start()
        }

        fun enqueueRaw(contentType: String, body: String) { queue.add(contentType to body) }
        fun requestCount() = count
        fun lastPath() = path.orEmpty()
        override fun close() = server.stop(0)
    }
}
