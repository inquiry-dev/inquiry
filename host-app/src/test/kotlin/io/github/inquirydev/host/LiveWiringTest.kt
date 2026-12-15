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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Offline wiring verification for both Live adapters against a local fake HTTP server.
 * This is NOT live acceptance: no real endpoint or credential is used.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE)
class LiveWiringTest {
    @After fun reset() = LiveModelRegistry.reset()

    @Test(timeout = 20_000) fun openAiLiveWiringThroughInquiryWithFakeEndpoint() = runBlocking {
        FakeServer().use { server ->
            server.enqueueSse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"lookup","type":"function","function":{"name":"search_notes","arguments":"{\"from\":\"2026-12-07\",\"until\":\"2026-12-14\",\"query\":\"meeting\"}"}}]},"finish_reason":"tool_calls"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2}}""",
                "[DONE]",
            )
            server.enqueueSse(
                """{"choices":[{"delta":{"content":"2026-12-07 · Planning meeting — review sketches\n2026-12-13 · Team meeting — confirm delivery"},"finish_reason":"stop"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":5,"completion_tokens":4}}""",
                "[DONE]",
            )
            var credentialCalls = 0
            LiveModelRegistry.configure(
                openAi = LiveModelConfig("http://127.0.0.1:${server.port}/test/v1", "fixture-model"),
                credentialProvider = { credentialCalls++; "fixture-token" },
            )
            val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_OPENAI)
            assertEquals(null, LiveModelRegistry.unavailableReason(selection))
            val inquiry = Inquiry(mapOf(LIVE_OPENAI_MODEL to { LiveModelRegistry.createClient(selection) }))
            Notes().register(inquiry)
            val report = ComparisonRunner.run(
                listOf(ComparisonScenarios.all.first()),
                ComparisonAcceptanceKind.WIRING_VERIFICATION,
                selection,
            ) { scenario ->
                val handle = inquiry.submit(TaskRequest(scenario.instruction, selection.modelClientId))
                val result = handle.awaitResult() as TaskResult.Completed
                ComparisonOutcome(result.text, handle.state.value.steps.flatMap { it.exchanges }.map { it.result.value.toString() })
            }
            val entry = report.entries.single()
            assertTrue(entry.differences.toString(), entry.differences.isEmpty())
            assertEquals(ComparisonAcceptanceKind.WIRING_VERIFICATION, entry.acceptanceKind)
            assertTrue(entry.endpoint!!.contains("/test/v1"))
            assertEquals("fixture-model", entry.modelId)
            assertTrue(credentialCalls >= 2)
            assertEquals(2, server.requestCount())
            assertTrue(server.authorization().startsWith("Bearer "))
        }
    }

    private class FakeServer : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val queue = LinkedBlockingQueue<Pair<String, String>>()
        @Volatile private var count = 0
        @Volatile private var auth: String? = null
        @Volatile private var path: String? = null
        val port get() = server.address.port

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    count++
                    auth = exchange.requestHeaders.getFirst("Authorization") ?: exchange.requestHeaders.getFirst("x-api-key")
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

        fun enqueueSse(vararg data: String) {
            queue.add("text/event-stream" to data.joinToString("") { "data: $it\r\n\r\n" })
        }
        fun enqueueRaw(contentType: String, body: String) { queue.add(contentType to body) }
        fun requestCount() = count
        fun authorization() = auth.orEmpty()
        fun lastPath() = path.orEmpty()
        override fun close() = server.stop(0)
    }
}
