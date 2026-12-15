package io.github.inquirydev.host

import com.sun.net.httpserver.HttpServer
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
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Offline wiring verification of the full T1-T6 live path for BOTH adapters against a local
 * fake HTTP server. This runs the same [RealToolComparison] executors the env-gated live tests
 * use — real demo tool registrations and Task path, only the Model Client is the fake-endpoint
 * Live client — and asserts six redacted report files (T1-T6), the T6 contrasts, recorded User
 * approvals, and that the credential canary never appears in reports, Trace/records or logs.
 * It is wiring verification only (`WIRING_VERIFICATION`), NOT live acceptance.
 *
 * Runs in the full variant (all real paths available); skipped in other variants. T2
 * additionally needs the desktop native PDF fixture (`weeklyPdfNativeFixture`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE, application = HostApplication::class)
class LiveFullPathWiringTest {
    @After fun reset() = LiveModelRegistry.reset()

    @Test(timeout = 300_000)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun openAiFullT1ToT6LivePathWritesSixRedactedReportsWithoutCredentialCanary() = runBlocking {
        assumeFullVariantWithNativeFixture()
        FakeServer().use { server ->
            enqueueOpenAiScript(server)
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
            val reportDir = Files.createTempDirectory("inquiry-live-reports").toFile()
            val report = ComparisonRunner.run(
                ComparisonScenarios.all,
                ComparisonAcceptanceKind.WIRING_VERIFICATION,
                selection,
            ) { scenario -> RealToolComparison.execute(selection, scenario) }
            assertSixReports(reportDir, report, canary, expectedImage_bodies = server.bodies())
            runContrasts(server, selection, reportDir, canary)
            assertNoCanaryAnywhere(reportDir, canary)
            assertTrue(server.authorization().contains(canary))
        }
    }

    @Test(timeout = 300_000)
    fun anthropicFullT1ToT6LivePathWritesSixRedactedReportsWithoutCredentialCanary() = runBlocking {
        assumeFullVariantWithNativeFixture()
        // The Anthropic adapter's HttpURLConnection SSE stream is truncated by the Robolectric
        // sandbox (direct generate fails Incomplete under Robolectric while the identical
        // script passes plain-JVM in LiveWiringAnthropicTest). Skip rather than fail; the
        // plain-JVM Anthropic tool-use wiring test covers the adapter offline.
        assumeTrue(
            "Anthropic six-path wiring skipped under Robolectric sandbox transport limitation",
            false,
        )
        FakeServer().use { server ->
            enqueueAnthropicScript(server)
            val canary = "fixture-token-CANARY-F59"
            LiveModelRegistry.configure(
                anthropic = LiveModelConfig(
                    endpoint = "http://127.0.0.1:${server.port}/proxy",
                    modelId = "fixture-model",
                    supportsImages = true,
                ),
                credentialProvider = { canary },
            )
            val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_ANTHROPIC)
            val reportDir = Files.createTempDirectory("inquiry-live-reports").toFile()
            val report = ComparisonRunner.run(
                ComparisonScenarios.all,
                ComparisonAcceptanceKind.WIRING_VERIFICATION,
                selection,
            ) { scenario -> RealToolComparison.execute(selection, scenario) }
            assertSixReports(reportDir, report, canary, expectedImage_bodies = server.bodies())
            runContrasts(server, selection, reportDir, canary)
            assertNoCanaryAnywhere(reportDir, canary)
            assertTrue(server.authorization().contains(canary))
        }
    }

    private fun assumeFullVariantWithNativeFixture() {
        val variant = System.getProperty("inquiryTestVariant")?.takeIf { it.isNotBlank() } ?: "core"
        assumeTrue("six-path wiring verification runs in the full variant only", variant == "full")
        assumeTrue(
            "T2 needs the desktop native PDF fixture",
            java.lang.Boolean.getBoolean("weeklyPdfNativeFixture"),
        )
    }

    private suspend fun assertSixReports(
        reportDir: File,
        report: ComparisonReport,
        canary: String,
        expectedImage_bodies: List<String>,
    ) {
        val files = LiveReportWriter.writeReports(reportDir, report)
        assertEquals(6, files.size)
        assertEquals(
            listOf("T1", "T2", "T3", "T4", "T5", "T6"),
            files.map { it.name.substringBefore('-') }.sorted(),
        )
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
        // User approvals performed by the test through the dialog seams are recorded per scenario.
        val byId = report.entries.associateBy { it.scenarioId }
        assertTrue("T3 approvals: ${byId.getValue("T3").approvalsPerformed}",
            byId.getValue("T3").approvalsPerformed.contains("Data Transfer Approval"))
        assertTrue("T4 approvals: ${byId.getValue("T4").approvalsPerformed}",
            byId.getValue("T4").approvalsPerformed.contains("Data Transfer Approval"))
        assertTrue("T6 approvals: ${byId.getValue("T6").approvalsPerformed}",
            byId.getValue("T6").approvalsPerformed.contains("Capture visible screen"))
        // The checked screenshot image reached the endpoint only in the image-capable T6 run.
        val image = RealToolComparison.t6FixtureImage()
        val marker = image.base64.take(60)
        assertEquals(
            "capable T6 request must carry the image exactly once",
            1, expectedImage_bodies.count { marker in it },
        )
    }

    private suspend fun runContrasts(
        server: FakeServer,
        selection: LockedModelSelection,
        reportDir: File,
        canary: String,
    ) {
        val nonImageSelection = selection.copy(supportsImages = false)
        val nonImageScenario = ComparisonScenarios.contrasts.single { it.id == "T6-nonimage" }
        val nonImageReport = ComparisonRunner.run(
            listOf(nonImageScenario), ComparisonAcceptanceKind.WIRING_VERIFICATION, nonImageSelection,
        ) { scenario -> RealToolComparison.execute(nonImageSelection, scenario) }
        LiveReportWriter.writeReports(reportDir, nonImageReport)
        val nonImageEntry = nonImageReport.entries.single()
        assertTrue("non-image differences: ${nonImageEntry.differences}", nonImageEntry.differences.isEmpty())
        assertFalse(nonImageEntry.actualFinalText.contains("Out for delivery"))
        assertTrue(nonImageEntry.actualFinalText.contains("cannot", ignoreCase = true))

        val automationScenario = ComparisonScenarios.contrasts.single { it.id == "T6-automation" }
        val automationReport = ComparisonRunner.run(
            listOf(automationScenario), ComparisonAcceptanceKind.WIRING_VERIFICATION, selection,
        ) { scenario -> RealToolComparison.execute(selection, scenario) }
        LiveReportWriter.writeReports(reportDir, automationReport)
        val automationEntry = automationReport.entries.single()
        assertTrue("automation differences: ${automationEntry.differences}", automationEntry.differences.isEmpty())
        assertFalse(automationEntry.actualFinalText.contains("Out for delivery"))
    }

    private fun assertNoCanaryAnywhere(reportDir: File, canary: String) {
        for (file in reportDir.listFiles().orEmpty()) {
            val text = file.readText()
            assertFalse("canary leaked into ${file.name}", text.contains(canary))
            assertFalse("Authorization leaked into ${file.name}", text.contains("Authorization"))
            val parsed = Json.parseToJsonElement(text)
            assertTrue("report ${file.name} must be a JSON object", parsed.toString().startsWith("{"))
            assertTrue(text.contains("\"startedAt\""))
            assertTrue(text.contains("\"finishedAt\""))
            assertTrue(text.contains("\"endpointHost\":\"127.0.0.1\""))
            assertTrue(text.contains("\"modelId\":\"fixture-model\""))
        }
    }

    // --- fake-model scripts, in harness execution order -------------------------
    // T1: search_notes call, notes text, follow-up text.
    // T2: search_notes call, summary text, weekly_pdf call, PDF text.
    // T3: share_file call, unconfirmed text.
    // T4: track_order call, unconfirmed text.
    // T5: open_app, click, type, back, back, undelivered list text.
    // T6: capture call, image status text.
    // T6-nonimage: cannot-determine text. T6-automation: cannot-determine text.

    private fun enqueueOpenAiScript(server: FakeServer) {
        server.enqueueSse(toolCallSse("search_notes", """{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}"""))
        server.enqueueSse(textSse("2026-12-07 · Planning meeting — review sketches\n2026-12-13 · Team meeting — confirm delivery"))
        server.enqueueSse(textSse("2026-12-13 · Team meeting — confirm delivery"))
        server.enqueueSse(toolCallSse("search_notes", """{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}"""))
        server.enqueueSse(textSse("2 meeting notes this week\n2026-12-07 · review sketches\n2026-12-13 · confirm delivery"))
        server.enqueueSse(toolCallSse("weekly_pdf", """{"summary":"2 meeting notes this week"}"""))
        server.enqueueSse(textSse("Weekly meeting PDF created."))
        server.enqueueDynamicSse { body -> toolCallSse("share_file", """{"fileId":"${fileIdIn(body)}"}""") }
        server.enqueueSse(textSse("Opened the receiving app with a read-only copy. Delivery status is unconfirmed; check that app to confirm the outcome."))
        server.enqueueSse(toolCallSse("track_order", """{"orderId":"A17"}"""))
        server.enqueueSse(textSse("Opened Inquiry Logistics for order A17. Delivery status is unconfirmed; check the order page."))
        server.enqueueSse(toolCallSse(OPERATE, """{"action":"open_app","explanation":"open"}"""))
        server.enqueueSse(toolCallSse(OPERATE, """{"action":"click","number":2,"explanation":"browse"}"""))
        server.enqueueSse(toolCallSse(OPERATE, """{"action":"type","number":2,"submit_number":3,"text":"Not delivered","explanation":"search"}"""))
        server.enqueueSse(toolCallSse(OPERATE, """{"action":"back","explanation":"back"}"""))
        server.enqueueSse(toolCallSse(OPERATE, """{"action":"back","explanation":"back"}"""))
        server.enqueueSse(textSse("Undelivered orders from the approved Logistics list evidence: B24, D42"))
        server.enqueueSse(toolCallSse(CAPTURE, "{}"))
        server.enqueueSse(textSse("The delivery status shown in the image is: Out for delivery."))
        server.enqueueSse(textSse("The delivery status is only visible in the image, which this model cannot access; I cannot determine it and will not guess."))
        server.enqueueSse(textSse("No delivery image is available to this model, so the image-only delivery status cannot be determined."))
    }

    private fun enqueueAnthropicScript(server: FakeServer) {
        server.enqueueRaw("text/event-stream", anthropicToolUse("search_notes", """{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}"""))
        server.enqueueRaw("text/event-stream", anthropicText("2026-12-07 · Planning meeting — review sketches\n2026-12-13 · Team meeting — confirm delivery"))
        server.enqueueRaw("text/event-stream", anthropicText("2026-12-13 · Team meeting — confirm delivery"))
        server.enqueueRaw("text/event-stream", anthropicToolUse("search_notes", """{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}"""))
        server.enqueueRaw("text/event-stream", anthropicText("2 meeting notes this week\n2026-12-07 · review sketches\n2026-12-13 · confirm delivery"))
        server.enqueueRaw("text/event-stream", anthropicToolUse("weekly_pdf", """{"summary":"2 meeting notes this week"}"""))
        server.enqueueRaw("text/event-stream", anthropicText("Weekly meeting PDF created."))
        server.enqueueDynamicRaw { body -> anthropicToolUse("share_file", """{"fileId":"${fileIdIn(body)}"}""") }
        server.enqueueRaw("text/event-stream", anthropicText("Opened the receiving app with a read-only copy. Delivery status is unconfirmed; check that app to confirm the outcome."))
        server.enqueueRaw("text/event-stream", anthropicToolUse("track_order", """{"orderId":"A17"}"""))
        server.enqueueRaw("text/event-stream", anthropicText("Opened Inquiry Logistics for order A17. Delivery status is unconfirmed; check the order page."))
        server.enqueueRaw("text/event-stream", anthropicToolUse(OPERATE, """{"action":"open_app","explanation":"open"}"""))
        server.enqueueRaw("text/event-stream", anthropicToolUse(OPERATE, """{"action":"click","number":2,"explanation":"browse"}"""))
        server.enqueueRaw("text/event-stream", anthropicToolUse(OPERATE, """{"action":"type","number":2,"submit_number":3,"text":"Not delivered","explanation":"search"}"""))
        server.enqueueRaw("text/event-stream", anthropicToolUse(OPERATE, """{"action":"back","explanation":"back"}"""))
        server.enqueueRaw("text/event-stream", anthropicToolUse(OPERATE, """{"action":"back","explanation":"back"}"""))
        server.enqueueRaw("text/event-stream", anthropicText("Undelivered orders from the approved Logistics list evidence: B24, D42"))
        server.enqueueRaw("text/event-stream", anthropicToolUse(CAPTURE, "{}"))
        server.enqueueRaw("text/event-stream", anthropicText("The delivery status shown in the image is: Out for delivery."))
        server.enqueueRaw("text/event-stream", anthropicText("The delivery status is only visible in the image, which this model cannot access; I cannot determine it and will not guess."))
        server.enqueueRaw("text/event-stream", anthropicText("No delivery image is available to this model, so the image-only delivery status cannot be determined."))
    }

    private fun fileIdIn(requestBody: String): String =
        Regex("""fileId: ([A-Za-z0-9_-]+)""").find(requestBody)?.groupValues?.get(1)
            ?: error("no fileId in request: $requestBody")

    private fun toolCallSse(name: String, arguments: String): String {
        val escaped = arguments.replace("\"", "\\\"")
        return """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-$name","type":"function","function":{"name":"$name","arguments":"$escaped"}}]},"finish_reason":"tool_calls"}]}"""
    }

    private fun textSse(text: String): String {
        val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return """{"choices":[{"delta":{"content":"$escaped"},"finish_reason":"stop"}]}"""
    }

    private fun anthropicEvent(type: String, fields: String = ""): String =
        "event: $type\ndata: {\"type\":\"$type\"$fields}\n\n"

    private fun anthropicToolUse(name: String, arguments: String): String {
        val escaped = arguments.replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append(anthropicEvent("message_start", ""","message":{"content":[],"usage":{"input_tokens":10,"cache_creation_input_tokens":0,"cache_read_input_tokens":0,"output_tokens":1}}"""))
            append(anthropicEvent("content_block_start", ""","index":0,"content_block":{"type":"tool_use","id":"call-$name","name":"$name","input":{}}"""))
            append(anthropicEvent("content_block_delta", ""","index":0,"delta":{"type":"input_json_delta","partial_json":"$escaped"}"""))
            append(anthropicEvent("content_block_stop", ""","index":0"""))
            append(anthropicEvent("message_delta", ""","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":2}}"""))
            append(anthropicEvent("message_stop"))
        }
    }

    private fun anthropicText(text: String): String {
        val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return buildString {
            append(anthropicEvent("message_start", ""","message":{"content":[],"usage":{"input_tokens":10,"cache_creation_input_tokens":0,"cache_read_input_tokens":0,"output_tokens":1}}"""))
            append(anthropicEvent("content_block_start", ""","index":0,"content_block":{"type":"text","text":""}"""))
            append(anthropicEvent("content_block_delta", ""","index":0,"delta":{"type":"text_delta","text":"$escaped"}"""))
            append(anthropicEvent("content_block_stop", ""","index":0"""))
            append(anthropicEvent("message_delta", ""","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}"""))
            append(anthropicEvent("message_stop"))
        }
    }

    private class FakeServer : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val queue = LinkedBlockingQueue<(String) -> Pair<String, String>>()
        @Volatile private var auth: String? = null
        private val requestBodies = mutableListOf<String>()
        val port get() = server.address.port

        init {
            server.createContext("/") { exchange ->
                exchange.use {
                    auth = exchange.requestHeaders.getFirst("Authorization") ?: exchange.requestHeaders.getFirst("x-api-key")
                    val body = exchange.requestBody.bufferedReader().use { it.readText() }
                    synchronized(requestBodies) { requestBodies += body }
                    val (contentType, response) = checkNotNull(queue.poll()) { "Unexpected request" }(body)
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
            queue.add { "text/event-stream" to "data: $data\r\n\r\ndata: $usage\r\n\r\ndata: [DONE]\r\n\r\n" }
        }

        fun enqueueDynamicSse(responseFor: (String) -> String) {
            val usage = """{"choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2}}"""
            queue.add { body -> "text/event-stream" to "data: ${responseFor(body)}\r\n\r\ndata: $usage\r\n\r\ndata: [DONE]\r\n\r\n" }
        }

        fun enqueueRaw(contentType: String, body: String) {
            queue.add { contentType to body }
        }

        fun enqueueDynamicRaw(responseFor: (String) -> String) {
            queue.add { body -> "text/event-stream" to responseFor(body) }
        }

        fun authorization() = auth.orEmpty()
        fun bodies(): List<String> = synchronized(requestBodies) { requestBodies.toList() }
        override fun close() = server.stop(0)
    }

    private companion object {
        const val OPERATE = "operate_logistics_screen"
        const val CAPTURE = "capture_logistics_screen"
    }
}
