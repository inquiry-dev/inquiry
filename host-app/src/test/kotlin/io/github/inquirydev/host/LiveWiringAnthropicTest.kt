package io.github.inquirydev.host

import com.sun.net.httpserver.HttpServer
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelClient
import io.github.inquirydev.NetworkModelClient
import io.github.inquirydev.TaskLimits
import io.github.inquirydev.TaskPauseReason
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Plain-JVM Anthropic wiring verification against a loopback Messages endpoint.
 */
class LiveWiringAnthropicTest {
    @get:Rule val directory = TemporaryFolder()
    @After fun reset() = LiveModelRegistry.reset()

    @Test(timeout = 20_000) fun resumeRequiresTheSameConfigurationButAcceptsFreshCredentials() = runBlocking {
        FakeServer().use { server ->
            val original = LiveModelConfig("http://127.0.0.1:${server.port}/fixture", "fixture", supportsImages = true)
            LiveModelRegistry.configure(anthropic = original, credentialProvider = { error("offline") })
            val locked = LiveModelRegistry.selection(ComparisonModelKind.LIVE_ANTHROPIC)
            // The HTTP adapters bypass connectivity checks on loopback. Park via a network-only client.
            val offline = Inquiry(
                mapOf(locked.modelClientId to { NetworkModelClient { _, _ -> error("offline") } }),
                directory.root, MutableStateFlow(false),
            )
            suspend fun pausedTask(): String {
                val task = offline.submit(TaskRequest("test", locked.modelClientId, limits = TaskLimits(networkWaitTimeoutMillis = 100)))
                task.state.first { it.pauseReason == TaskPauseReason.NetworkTimeout }
                return task.id
            }
            val missing = pausedTask()
            val available = pausedTask()
            LiveModelRegistry.reset()
            LiveModelRegistry.configure(anthropic = original.copy(supportsImages = false), credentialProvider = { "other-key" })
            server.enqueueRaw("text/event-stream", AnthropicSse.text("fixture"))
            val changed = Inquiry(LiveModelRegistry.models(), directory.root)
            assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientMissing),
                changed.resume(missing)!!.awaitResult())
            assertEquals(0, server.requestCount())
            LiveModelRegistry.configure(anthropic = original, credentialProvider = { "fresh-key" })
            val restored = Inquiry(LiveModelRegistry.models(), directory.root)
            assertTrue(restored.resume(available)!!.awaitResult() is TaskResult.Completed)
            assertEquals(1, server.requestCount())
            val record = restored.record(available)!!
            assertEquals(locked.modelClientId, record.request.modelClientId)
            assertFalse(record.toString().contains("fresh-key"))
            assertFalse(record.toString().contains(original.endpoint))
        }
    }

    @Test(timeout = 20_000) fun queuedTaskKeepsItsEndpointModelAndCredentialSource() = runBlocking {
        FakeServer().use { original ->
            FakeServer().use { replacement ->
                original.enqueueRaw("text/event-stream", AnthropicSse.text("original"))
                replacement.enqueueRaw("text/event-stream", AnthropicSse.text("replacement"))
                val release = CompletableDeferred<Unit>()
                val started = CompletableDeferred<Unit>()
                var calls = 0
                LiveModelRegistry.configure(
                    anthropic = LiveModelConfig("http://127.0.0.1:${original.port}/first", "first-model"),
                    credentialProvider = { calls++; "first-key" },
                )
                val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_ANTHROPIC)
                val inquiry = Inquiry(LiveModelRegistry.models() + ("block" to {
                    ModelClient { _, _ -> started.complete(Unit); release.await(); TokenUsage(0, 0) }
                }))
                inquiry.submit(TaskRequest("block", "block"))
                started.await()
                val queued = inquiry.submit(TaskRequest("test", selection.modelClientId))
                try {
                    assertEquals(queued.id, inquiry.queue().single().id)
                    assertEquals(0, calls)
                    LiveModelRegistry.configure(
                        anthropic = LiveModelConfig("http://127.0.0.1:${replacement.port}/second", "second-model"),
                        credentialProvider = { "second-key" },
                    )
                } finally {
                    release.complete(Unit)
                }
                assertTrue(queued.awaitResult() is TaskResult.Completed)
                assertEquals(0, replacement.requestCount())
                assertEquals(1, calls)
                assertEquals("/first/v1/messages", original.lastPath())
                assertEquals("first-model", Json.parseToJsonElement(original.lastBody()).jsonObject["model"]!!.jsonPrimitive.content)
            }
        }
    }

    @Test(timeout = 20_000) fun anthropicLiveWiringThroughInquiryWithFakeEndpoint() = runBlocking {
        FakeServer().use { server ->
            server.enqueueRaw("text/event-stream", AnthropicSse.text("2026-12-07 review sketches 2026-12-13 confirm delivery"))
            var credentialCalls = 0
            LiveModelRegistry.configure(
                anthropic = LiveModelConfig("http://127.0.0.1:${server.port}/proxy", "fixture-model"),
                credentialProvider = { credentialCalls++; "fixture-key" },
            )
            val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_ANTHROPIC)
            assertEquals(null, LiveModelRegistry.unavailableReason(selection))
            val inquiry = Inquiry(LiveModelRegistry.models())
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
            server.enqueueRaw("text/event-stream", AnthropicSse.toolUse("search_notes", """{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}"""))
            server.enqueueRaw("text/event-stream", AnthropicSse.text("2026-12-07 review sketches 2026-12-13 confirm delivery"))
            LiveModelRegistry.configure(
                anthropic = LiveModelConfig("http://127.0.0.1:${server.port}/proxy", "fixture-model"),
                credentialProvider = { "fixture-key" },
            )
            val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_ANTHROPIC)
            val inquiry = Inquiry(LiveModelRegistry.models())
            Notes().register(inquiry)
            val result = inquiry.submit(TaskRequest(FIND_MEETINGS, selection.modelClientId)).awaitResult()
            assertTrue("result was $result", result is TaskResult.Completed)
            assertTrue((result as TaskResult.Completed).text.contains("review sketches"))
            assertEquals(2, server.requestCount())
            val messages = Json.parseToJsonElement(server.lastBody()).jsonObject.getValue("messages").jsonArray
            val toolResult = messages.last().jsonObject.getValue("content").jsonArray.single().jsonObject
            assertEquals("tool_result", toolResult.getValue("type").jsonPrimitive.content)
            assertEquals("call-search_notes", toolResult.getValue("tool_use_id").jsonPrimitive.content)
            val resultText = toolResult.getValue("content").jsonArray.single().jsonObject.getValue("text")
            val notes = Json.parseToJsonElement(resultText.jsonPrimitive.content).jsonArray
            assertEquals(
                listOf("2026-12-07", "2026-12-13"),
                notes.map { it.jsonObject.getValue("date").jsonPrimitive.content },
            )
        }
    }

    private class FakeServer : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val queue = LinkedBlockingQueue<Pair<String, String>>()
        @Volatile private var count = 0
        @Volatile private var path: String? = null
        @Volatile private var requestBody = ""
        val port get() = server.address.port

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    count++
                    path = exchange.requestURI.path
                    requestBody = exchange.requestBody.bufferedReader().use { it.readText() }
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
        fun lastBody() = requestBody
        override fun close() = server.stop(0)
    }
}
