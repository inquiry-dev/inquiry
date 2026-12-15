package io.github.inquirydev.host

import com.sun.net.httpserver.HttpServer
import io.github.inquirydev.Inquiry
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Offline end-to-end wiring verification of the full T1-T6 live path against a local fake
 * OpenAI-compatible HTTP server. This runs the same [LiveComparisonHarness] executors and
 * [LiveReportWriter] the env-gated live tests use, with a fake endpoint and a credential
 * canary. It is wiring verification only (`WIRING_VERIFICATION`), NOT live acceptance: no
 * real endpoint, model or credential is involved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE)
class LiveFullPathWiringTest {
    @After fun reset() = LiveModelRegistry.reset()

    @Test(timeout = 60_000) fun fullT1ToT6LivePathWritesSixRedactedReportsWithoutCredentialCanary() = runBlocking {
        FakeServer().use { server ->
            // Scripted fake-model responses, in harness execution order:
            // T1 parent tool call, T1 parent text, T1 follow-up text,
            // T2 tool call + text, T3 tool call + text, T4 tool call + text,
            // T5 tool call + text, T6 capable text, T6 non-image contrast text,
            // T6 automation contrast text.
            server.enqueueSse(toolCallSse("search_notes", """{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}"""))
            server.enqueueSse(textSse("2026-12-07 · Planning meeting — review sketches\n2026-12-13 · Team meeting — confirm delivery"))
            server.enqueueSse(textSse("2026-12-13 · Team meeting — confirm delivery"))
            server.enqueueSse(toolCallSse("weekly_pdf", "{}"))
            server.enqueueSse(textSse("Weekly meeting PDF created."))
            server.enqueueSse(toolCallSse("share_file", """{"fileId":"sample"}"""))
            server.enqueueSse(textSse("Opened the receiving app with a read-only copy. Delivery status is unconfirmed; check that app to confirm the outcome."))
            server.enqueueSse(toolCallSse("track_order", """{"orderId":"A17"}"""))
            server.enqueueSse(textSse("Opened Inquiry Logistics for order A17. Delivery status is unconfirmed; check the order page."))
            server.enqueueSse(toolCallSse("list_orders", "{}"))
            server.enqueueSse(textSse("Not delivered orders: B24, D42."))
            server.enqueueSse(textSse("The delivery status shown in the image is: Out for delivery."))
            server.enqueueSse(textSse("The delivery status is only visible in the image, which this model cannot access; I cannot determine it and will not guess."))
            server.enqueueSse(textSse("No delivery image is available to this model, so the image-only delivery status cannot be determined."))

            val canary = "fixture-token-CANARY-F59"
            LiveModelRegistry.configure(
                openAi = LiveModelConfig(
                    endpoint = "http://127.0.0.1:${server.port}/test/v1",
                    modelId = "fixture-model",
                    supportsImages = true,
                ),
                credentialProvider = { canary },
            )
            val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_OPENAI)
            assertEquals(null, LiveModelRegistry.unavailableReason(selection))
            val inquiry = Inquiry(mapOf(LIVE_OPENAI_MODEL to { LiveModelRegistry.createClient(selection) }))
            LiveComparisonHarness.registerTools(inquiry)

            val image = LiveComparisonHarness.t6FixtureImage()
            val reportDir = Files.createTempDirectory("inquiry-live-reports").toFile()
            val scenarios = ComparisonScenarios.all
            val report = ComparisonRunner.run(
                scenarios,
                ComparisonAcceptanceKind.WIRING_VERIFICATION,
                selection,
            ) { scenario -> LiveComparisonHarness.execute(inquiry, selection, scenario, image) }
            val files = LiveReportWriter.writeReports(reportDir, report)
            assertEquals(6, files.size)
            assertEquals(listOf("T1", "T2", "T3", "T4", "T5", "T6"), files.map { it.name.substringBefore('-') }.sorted())
            for (entry in report.entries) {
                assertEquals("differences for ${entry.scenarioId}: ${entry.differences}", emptyList<String>(), entry.differences)
                assertEquals(ComparisonAcceptanceKind.WIRING_VERIFICATION, entry.acceptanceKind)
                assertFalse(entry.isLiveAcceptance)
                assertTrue(entry.startedAt.isNotBlank())
                assertTrue(entry.finishedAt.isNotBlank())
                assertEquals("127.0.0.1", entry.endpointHost)
                assertFalse(
                    "handed-off reported as completed for ${entry.scenarioId}",
                    HandedOffCheck.reportsHandedOffAsCompleted(entry.actualFinalText, entry.actualToolResults),
                )
            }
            // The image reached the fake endpoint for the image-capable T6 run, and the
            // credential was actually presented there (proving the canary was live).
            val imageMarker = image.base64.take(60)
            assertTrue("capable T6 request must carry the image", server.bodies().any { imageMarker in it })
            assertTrue(server.authorization().contains(canary))

            // T6 contrasts: a model declared non-image, and automation (no image at all),
            // must report evidence unavailable and never guess the image-only status.
            val nonImageSelection = selection.copy(supportsImages = false)
            val nonImageScenario = ComparisonScenarios.contrasts.single { it.id == "T6-nonimage" }
            val nonImageReport = ComparisonRunner.run(
                listOf(nonImageScenario), ComparisonAcceptanceKind.WIRING_VERIFICATION, nonImageSelection,
            ) { scenario -> LiveComparisonHarness.execute(inquiry, nonImageSelection, scenario, image) }
            val nonImageFiles = LiveReportWriter.writeReports(reportDir, nonImageReport)
            val nonImageEntry = nonImageReport.entries.single()
            assertTrue("non-image differences: ${nonImageEntry.differences}", nonImageEntry.differences.isEmpty())
            assertFalse(nonImageEntry.actualFinalText.contains("Out for delivery"))
            assertTrue(nonImageEntry.actualFinalText.contains("cannot", ignoreCase = true))
            assertEquals(1, nonImageFiles.size)

            val automationScenario = ComparisonScenarios.contrasts.single { it.id == "T6-automation" }
            val automationReport = ComparisonRunner.run(
                listOf(automationScenario), ComparisonAcceptanceKind.WIRING_VERIFICATION, selection,
            ) { scenario -> LiveComparisonHarness.execute(inquiry, selection, scenario, image = null) }
            LiveReportWriter.writeReports(reportDir, automationReport)
            val automationEntry = automationReport.entries.single()
            assertTrue("automation differences: ${automationEntry.differences}", automationEntry.differences.isEmpty())
            assertFalse(automationEntry.actualFinalText.contains("Out for delivery"))

            // Neither the non-image nor the no-image request carried the image bytes.
            val bodies = server.bodies()
            assertEquals(1, bodies.count { imageMarker in it })

            // Credential canary must never appear in any report file, nor in the Trace/record
            // observable from the Tasks, nor in final summaries. Reports also carry no
            // Authorization header text and no raw request body marker.
            for (file in reportDir.listFiles().orEmpty()) {
                val text = file.readText()
                assertFalse("canary leaked into ${file.name}", text.contains(canary))
                assertFalse("Authorization leaked into ${file.name}", text.contains("Authorization"))
                assertFalse("endpoint path leaked into ${file.name}", text.contains("/test/v1"))
                val parsed = Json.parseToJsonElement(text)
                assertTrue("report ${file.name} must be a JSON object", parsed.toString().startsWith("{"))
                assertTrue(text.contains("\"startedAt\""))
                assertTrue(text.contains("\"finishedAt\""))
                assertTrue(text.contains("\"endpointHost\":\"127.0.0.1\""))
                assertTrue(text.contains("\"modelId\":\"fixture-model\""))
            }
            val traces = inquiry.unfinished().joinToString("\n") { it.toString() }
            assertFalse("canary leaked into Trace/records", traces.contains(canary))
        }
    }

    private fun toolCallSse(name: String, arguments: String): String {
        val escaped = arguments.replace("\"", "\\\"")
        return """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-$name","type":"function","function":{"name":"$name","arguments":"$escaped"}}]},"finish_reason":"tool_calls"}]}"""
    }

    private fun textSse(text: String): String {
        val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return """{"choices":[{"delta":{"content":"$escaped"},"finish_reason":"stop"}]}"""
    }

    private class FakeServer : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val queue = LinkedBlockingQueue<Pair<String, String>>()
        @Volatile private var auth: String? = null
        private val requestBodies = mutableListOf<String>()
        val port get() = server.address.port

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    auth = exchange.requestHeaders.getFirst("Authorization") ?: exchange.requestHeaders.getFirst("x-api-key")
                    val body = exchange.requestBody.bufferedReader().use { it.readText() }
                    synchronized(requestBodies) { requestBodies += body }
                    val (contentType, response) = checkNotNull(queue.poll()) { "Unexpected request" }
                    val bytes = response.toByteArray()
                    exchange.responseHeaders.set("Content-Type", contentType)
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
            }
            server.start()
        }

        fun enqueueSse(data: String) {
            val usage = """{"choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2}}"""
            queue.add("text/event-stream" to "data: $data\r\n\r\ndata: $usage\r\n\r\ndata: [DONE]\r\n\r\n")
        }

        fun authorization() = auth.orEmpty()
        fun bodies(): List<String> = synchronized(requestBodies) { requestBodies.toList() }
        override fun close() = server.stop(0)
    }
}
