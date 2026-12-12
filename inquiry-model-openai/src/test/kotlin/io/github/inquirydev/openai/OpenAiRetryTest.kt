package io.github.inquirydev.openai

import com.sun.net.httpserver.HttpExchange
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.PartialModelResponseException
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolDefinition
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiRetryTest {
    @Test(timeout = 12_000)
    fun failedConnectionsAndRoleOnlyStreamsCanRetryBeforeAnyContent() = runBlocking {
        LocalEndpoint(
            { close() },
            { sse("""{"choices":[{"delta":{"role":"assistant","content":""}}]}""") },
            { sse(FINAL_TEXT, USAGE, "[DONE]") },
        ).use { endpoint ->
            var credentialsIssued = 0
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) { "fake-${++credentialsIssued}" }
            val text = mutableListOf<String>()

            assertEquals(TokenUsage(4, 2), client.generate("Search notes") { text.add(it) })
            assertEquals(listOf("Done"), text)
            assertEquals(
                listOf("Bearer fake-1", "Bearer fake-2", "Bearer fake-3"),
                List(3) { endpoint.nextRequest().authorization },
            )
            assertEquals(3, endpoint.requestCount)
        }
    }

    @Test(timeout = 12_000)
    fun rateLimitRetryHonorsSecondsAndServiceUnavailableRefreshesCredentialsEvenWithZeroDelay() = runBlocking {
        LocalEndpoint(
            { retryableStatus(429, "1") },
            { retryableStatus(503, "0") },
            { sse(FINAL_TEXT, USAGE, "[DONE]") },
        ).use { endpoint ->
            var credentialsIssued = 0
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) { "fake-${++credentialsIssued}" }

            assertEquals(TokenUsage(4, 2), client.generate("Search notes") {})
            val (first, second, third) = List(3) { endpoint.nextRequest() }
            assertEquals(
                listOf("Bearer fake-1", "Bearer fake-2", "Bearer fake-3"),
                listOf(first.authorization, second.authorization, third.authorization),
            )
            assertTrue(TimeUnit.NANOSECONDS.toMillis(second.receivedAt - first.receivedAt) >= 950)
            assertEquals(3, endpoint.requestCount)
        }
    }

    @Test(timeout = 12_000)
    fun dateBasedRetryAfterIsHonoredAndLongWaitsEndWithoutAnEarlyRetry() = runBlocking {
        val retryAt = Instant.now().plusSeconds(3).truncatedTo(ChronoUnit.SECONDS)
        val date = DateTimeFormatter.RFC_1123_DATE_TIME.format(retryAt.atOffset(ZoneOffset.UTC))
        LocalEndpoint(
            { retryableStatus(503, date) },
            { retryableStatus(429, "3600") },
        ).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) { "fake-token" }
            val failure = runCatching { client.generate("Search notes") {} }.exceptionOrNull() as OpenAiModelException

            assertEquals(429, failure.statusCode)
            endpoint.nextRequest()
            assertTrue(endpoint.nextRequest().receivedWallTime >= retryAt.toEpochMilli() - 40)
            assertEquals(2, endpoint.requestCount)
        }
    }

    @Test(timeout = 12_000)
    fun repeatedServerFailuresStopAfterTwoRetries() = runBlocking {
        val overloaded: HttpExchange.() -> Unit = { sendResponseHeaders(502, -1) }
        LocalEndpoint(overloaded, overloaded, overloaded).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) { "fake-token" }
            val failure = runCatching { client.generate("Search notes") {} }.exceptionOrNull() as OpenAiModelException
            assertEquals(502, failure.statusCode)
            assertEquals(3, endpoint.requestCount)
        }
    }

    @Test(timeout = 12_000)
    fun clientErrorsAndRedirectsAreTerminalAndOmitTheResponseBodyFromErrors() = runBlocking {
        for (status in listOf(302, 400, 401)) {
            LocalEndpoint({
                val body = "Private echo of fake-secret".encodeToByteArray()
                responseHeaders.set("Location", "/another-path")
                sendResponseHeaders(status, body.size.toLong())
                responseBody.use { it.write(body) }
            }).use { endpoint ->
                val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) { "fake-secret" }
                val failure = runCatching { client.generate("Search notes") {} }.exceptionOrNull() as OpenAiModelException
                assertEquals(status, failure.statusCode)
                assertFalse(failure.stackTraceToString().contains("fake-secret"))
                assertEquals(1, endpoint.requestCount)
            }
        }
    }

    @Test(timeout = 12_000)
    fun credentialErrorsAndInvalidHeaderValuesAreSafeAndNeverRetried() = runBlocking {
        val providers: List<suspend () -> String> = listOf(
            { error("fake-secret") },
            { "fake-secret\nInvalid header value" },
        )
        for (provider in providers) {
            LocalEndpoint().use { endpoint ->
                var attempts = 0
                val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) {
                    attempts++
                    provider()
                }
                val failure = runCatching { client.generate("Search notes") {} }.exceptionOrNull()
                assertTrue(failure is OpenAiModelException)
                assertFalse(failure!!.stackTraceToString().contains("fake-secret"))
                assertEquals(1, attempts)
                assertEquals(0, endpoint.requestCount)
            }
        }
    }

    @Test(timeout = 12_000)
    fun textAndUnfinishedToolArgumentsBothPreventClientRetriesAfterDisconnect() = runBlocking {
        val text = """{"choices":[{"delta":{"content":"Searching..."}}]}"""
        val tool = """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"lookup","type":"function","function":{"name":"search_notes","arguments":"{"}}]}}]}"""
        val offered = listOf(ToolDefinition("search_notes", "Search notes", "{}"))
        for ((frame, expected) in listOf(text to listOf(ModelOutput.Text("Searching...")), tool to emptyList())) {
            LocalEndpoint({ sse(frame) }).use { endpoint ->
                val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) { "fake-token" }
                val emitted = mutableListOf<ModelOutput>()
                val request = ModelRequest("Search notes", offered, emptyList())
                val failure = runCatching { client.generate(request) { emitted.add(it) } }.exceptionOrNull()

                assertTrue(failure is PartialModelResponseException)
                assertEquals(expected, emitted)
                assertEquals(1, endpoint.requestCount)
            }
        }
    }

    @Test(timeout = 12_000)
    fun cancellingAReadStopsEvenWhileTheHttpConnectionIsStillOpen() = runBlocking {
        val release = CountDownLatch(1)
        val firstDelta = CompletableDeferred<String>()
        LocalEndpoint({
            stream {
                write("data: $FINAL_TEXT\n\n".encodeToByteArray())
                flush()
                release.await(6, TimeUnit.SECONDS)
            }
        }).use { endpoint ->
            try {
                val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) { "fake-token" }
                val job = launch { client.generate("Search notes") { firstDelta.complete(it) } }
                assertEquals("Done", withTimeout(3_000) { firstDelta.await() })
                withTimeout(2_000) { job.cancelAndJoin() }
                assertEquals(1, endpoint.requestCount)
            } finally {
                release.countDown()
            }
        }
    }

    private companion object {
        const val FINAL_TEXT = """{"choices":[{"delta":{"content":"Done"},"finish_reason":"stop"}]}"""
        const val USAGE = """{"choices":[],"usage":{"prompt_tokens":4,"completion_tokens":2}}"""
    }
}
