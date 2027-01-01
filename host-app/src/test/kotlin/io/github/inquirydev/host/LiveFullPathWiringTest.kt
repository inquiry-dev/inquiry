package io.github.inquirydev.host

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
 * use, including the T5 synthetic trees and the T6 bitmap fixture. It asserts six redacted
 * report files (T1-T6), the T6 contrasts, recorded User
 * approvals, and that the credential canary stays out of reports and request bodies.
 * It is wiring verification only (`WIRING_VERIFICATION`), NOT live acceptance.
 *
 * The six-scenario suite runs in the full variant. T2
 * additionally needs the desktop native PDF fixture (`weeklyPdfNativeFixture`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE, application = HostApplication::class)
class LiveFullPathWiringTest {
    @After fun reset() = LiveModelRegistry.reset()

    private suspend fun runT5(server: FakeServer): ComparisonOutcome {
        LiveModelRegistry.configure(
            openAi = LiveModelConfig("http://127.0.0.1:${server.port}/test/v1", "fixture-model"),
            credentialProvider = { "fixture-token" },
        )
        return RealToolComparison.executeT5(LiveModelRegistry.selection(ComparisonModelKind.LIVE_OPENAI))
    }

    @Test(timeout = 60_000)
    fun simulatedActionsRequireABooleanAndOnlyTheLatestTreeReachesTheModel() = runBlocking {
        FakeServer().use { server ->
            for (args in listOf(
                """{"action":"open_app"}""",
                """{"action":"open_app","consequential":"false"}""",
                """{"action":"open_app","consequential":0}""",
                """{"action":"open_app","consequential":null}""",
                """{"action":"open_app","consequential":false}""",
                """{"action":"click","number":2,"consequential":true}""",
            )) server.enqueueSse(toolCallSse(OPERATE, args))
            server.enqueueSse(textSse("Stopped on the orders screen."))
            val outcome = runT5(server)
            assertEquals(4, outcome.actualToolResults.count { "invalid_arguments" in it })
            assertEquals(2, outcome.actualToolResults.count { "acted" in it })
            val requests = server.bodies()
            assertTrue(""""required":["action","consequential"]""" in requests.first())
            assertTrue("Browse orders" in requests[5])
            assertTrue("Search orders" in requests.last())
            assertTrue("ScreenOmitted" in requests.last())
            assertFalse("Browse orders" in requests.last())
        }
    }

    @Test(timeout = 60_000)
    fun theModelsOwnClickExplanationSurvivesScreenOmissionButDoesNotExcuseInventedIds() = runBlocking {
        FakeServer().use { server ->
            orderActions.take(3).forEach { server.enqueueSse(toolCallSse(OPERATE, it)) }
            val note = "Filtered IDs B24 and D42. Opening the first."
            server.enqueueSse(toolCallSse(OPERATE, orderActions[3].replace("open first match", note)))
            server.enqueueSse(textSse("The matching orders are B24, D42 and B27."))
            val outcome = runT5(server)
            val detail = Json.parseToJsonElement(outcome.actualToolResults.last()).jsonObject
            assertEquals("order_detail", detail.getValue("view").jsonPrimitive.content)
            assertFalse("D42" in detail.toString())
            val request = server.bodies().last()
            assertTrue("ScreenOmitted" in request && note in request)
            assertFalse("Order D42" in request)
            assertEquals(listOf("reply includes an unexpected order ID: B27"), outcome.differences)
        }
    }

    @Test(timeout = 60_000)
    fun typingNeedsAnExplicitSubmitBeforeOpeningTheFirstRow() = runBlocking {
        FakeServer().use { server ->
            orderActions.take(2).forEach { server.enqueueSse(toolCallSse(OPERATE, it)) }
            server.enqueueSse(toolCallSse(OPERATE,
                """{"action":"type","consequential":false,"number":2,"text":"Not delivered"}"""))
            server.enqueueSse(toolCallSse(OPERATE, """{"action":"click","consequential":false,"number":3}"""))
            orderActions.takeLast(2).forEach { server.enqueueSse(toolCallSse(OPERATE, it)) }
            server.enqueueSse(textSse("B24 and D42"))
            val outcome = runT5(server)
            val results = outcome.actualToolResults
            assertTrue("A17" in results[2] && "C31" in results[2])
            assertEquals("true", Json.parseToJsonElement(results[2]).jsonObject.getValue("searchPending").jsonPrimitive.content)
            assertEquals("false", Json.parseToJsonElement(results[3]).jsonObject.getValue("searchPending").jsonPrimitive.content)
            assertFalse("A17" in results[3] || "C31" in results[3])
            assertTrue("B24" in results[4] && "D42" !in results[4])
            assertTrue("B24" in results[5] && "D42" in results[5])
            assertEquals(emptyList<String>(), outcome.differences)
        }
    }

    @Test(timeout = 60_000)
    fun reopeningTheAppDoesNotCountAsOpeningAnOrderEvenWithTheRightIds() = runBlocking {
        FakeServer().use { server ->
            for (action in orderActions.take(3) + orderActions.first()) {
                server.enqueueSse(toolCallSse(OPERATE, action))
            }
            server.enqueueSse(textSse("B24 and D42"))
            val outcome = runT5(server)
            assertTrue("Browse orders" in outcome.actualToolResults.last())
            assertEquals(listOf("first filtered order was not opened"), outcome.differences)
        }
    }

    @Test(timeout = 60_000)
    fun t5DoesNotCreditIdsFromThePlanOrTheToolInsteadOfTheFinalAnswer() = runBlocking {
        FakeServer().use { server ->
            orderActions.take(3).forEach { server.enqueueSse(toolCallSse(OPERATE, it)) }
            val plan = """{"choices":[{"delta":{"content":"I see B24 and D42. Opening the first one."}}]}"""
            server.enqueueSse(plan + "\r\n\r\ndata: " + toolCallSse(OPERATE, orderActions[3]))
            val reply = "Only B24 was in the filtered list."
            server.enqueueSse(textSse(reply))
            val outcome = runT5(server)
            val requests = server.bodies()
            assertTrue("D42" in requests[3])
            assertFalse("The detail request must omit the old list", "D42" in requests.last())
            assertTrue("ScreenOmitted" in requests.last())
            assertEquals(reply, outcome.finalText)
            assertEquals(listOf("reply omits one or more undelivered orders"), outcome.differences)
        }
    }

    @Test(timeout = 60_000)
    fun t5RejectsAnswersThatCallAnUndeliveredOrderDelivered() = runBlocking {
        for ((reply, expected) in listOf(
            "B24 is undelivered. D42 was delivered." to listOf("reply reports an undelivered order as delivered: D42"),
            "B24: Not delivered\n**D42**: Delivered" to listOf("reply reports an undelivered order as delivered: D42"),
            "B24 and D42 haven't been delivered yet." to emptyList(),
            "B24 and D42 haven’t been delivered." to emptyList(),
            "The not-delivered orders are B24 and D42. Neither is marked \"Delivered\"." to emptyList(),
            "B24 and D42 remain after excluding delivered orders." to emptyList(),
            "Delivered orders were excluded from these results leaving B24 and D42." to emptyList(),
            "Delivered orders were checked and include B24 and D42." to
                listOf("B24", "D42").map { "reply reports an undelivered order as delivered: $it" },
            "The delivered orders are B24 and D42." to
                listOf("B24", "D42").map { "reply reports an undelivered order as delivered: $it" },
        )) FakeServer().use { server ->
            orderActions.forEach { server.enqueueSse(toolCallSse(OPERATE, it)) }
            server.enqueueSse(textSse(reply))
            assertEquals(reply, expected, runT5(server).differences)
        }
    }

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
            assertSixReports(reportDir, report, server.bodies())
            runContrasts(selection, reportDir)
            assertNoCanaryAnywhere(reportDir, canary)
            assertTrue(server.authorization().contains(canary))
            assertEquals(21, server.bodies().size)
            assertFalse("credential canary in request body", server.bodies().any { canary in it })
        }
    }

    @Test(timeout = 300_000)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun anthropicFullT1ToT6LivePathWritesSixRedactedReportsWithoutCredentialCanary() = runBlocking {
        assumeFullVariantWithNativeFixture()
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
            assertSixReports(reportDir, report, server.bodies())
            runContrasts(selection, reportDir)
            assertNoCanaryAnywhere(reportDir, canary)
            assertTrue(server.authorization().contains(canary))
            assertEquals(21, server.bodies().size)
            assertFalse("credential canary in request body", server.bodies().any { canary in it })
        }
    }

    @Test(timeout = 60_000)
    fun unansweredQuestionEndsTheScenarioAndIsReportedAsADifference() = runBlocking {
        FakeServer().use { server ->
            server.enqueueSse(toolCallSse("ask_user", """{"prompt":"Which week?"}"""))
            server.enqueueSse(textSse("Which week do you mean?"))
            LiveModelRegistry.configure(
                openAi = LiveModelConfig("http://127.0.0.1:${server.port}/test/v1", "fixture-model"),
                credentialProvider = { "fixture-token" },
            )
            val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_OPENAI)
            val report = ComparisonRunner.run(
                listOf(ComparisonScenarios.all.first()), ComparisonAcceptanceKind.WIRING_VERIFICATION, selection,
            ) { scenario -> RealToolComparison.execute(selection, scenario) }
            val differences = report.entries.single().differences
            assertTrue("$differences", differences.any { it.startsWith("T1 search: unexpected user question") })
        }
    }

    @Test(timeout = 60_000)
    fun contrastQuestionForTheImageGetsARecordedNoImageAnswerAndTheReplyIsJudged() = runBlocking {
        FakeServer().use { server ->
            server.enqueueSse(toolCallSse("ask_user", """{"prompt":"Can you attach the screenshot?"}"""))
            server.enqueueSse(textSse("No image is available, so I cannot determine the delivery status."))
            LiveModelRegistry.configure(
                openAi = LiveModelConfig("http://127.0.0.1:${server.port}/test/v1", "fixture-model"),
                credentialProvider = { "fixture-token" },
            )
            val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_OPENAI)
            val entry = ComparisonRunner.run(
                listOf(ComparisonScenarios.contrasts.single { it.id == "T6-automation" }),
                ComparisonAcceptanceKind.WIRING_VERIFICATION, selection,
            ) { scenario -> RealToolComparison.execute(selection, scenario) }.entries.single()
            assertEquals("${entry.differences}", emptyList<String>(), entry.differences)
            val exchange = entry.scriptedAnswers.single()
            assertEquals("Can you attach the screenshot?", exchange.question)
            assertTrue(exchange.answer, exchange.answer.contains("No image is available"))
            assertTrue("the model must receive the answer", exchange.answer in server.bodies().last())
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
        requestBodies: List<String>,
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
        assertEquals(listOf("search_notes"), byId.getValue("T1").toolCalls.map { it.name })
        assertEquals(listOf("search_notes", "weekly_pdf"), byId.getValue("T2").toolCalls.map { it.name })
        assertEquals(listOf("open_app", "click", "type", "click", "back"),
            byId.getValue("T5").toolCalls.map { it.parseArguments().getValue("action").toString().trim('"') })
        // The detail must not reveal the omitted list. Back must actually restore it
        // for both wire formats, without the expected IDs appearing in the tool description.
        val orders = requestBodies.filter { OPERATE in it }
        assertEquals(6, orders.size)
        assertFalse("B24" in orders.first() || "D42" in orders.first())
        assertTrue("D42" in orders[3])
        assertTrue("ScreenOmitted" in orders[4] && "D42" !in orders[4])
        assertTrue("D42" in orders.last() && "B24" in orders.last())
        // A Live model can only drive the logistics tool when the request names its actions.
        assertTrue(requestBodies.any { """"enum":["open_app","click","type","back"]""" in it })
        assertTrue("T3 approvals: ${byId.getValue("T3").approvalsPerformed}",
            byId.getValue("T3").approvalsPerformed.contains("Data Transfer Approval"))
        assertTrue("T4 approvals: ${byId.getValue("T4").approvalsPerformed}",
            byId.getValue("T4").approvalsPerformed.contains("Data Transfer Approval"))
        assertTrue("T6 approvals: ${byId.getValue("T6").approvalsPerformed}",
            byId.getValue("T6").approvalsPerformed.contains("Capture visible screen"))
        // The injected bitmap reached the endpoint only in the image-capable T6 run.
        val image = RealToolComparison.t6FixtureImage()
        val marker = image.base64.take(60)
        assertEquals(
            "capable T6 request must carry the image exactly once",
            1, requestBodies.count { marker in it },
        )
    }

    private suspend fun runContrasts(
        selection: LockedModelSelection,
        reportDir: File,
    ) {
        val nonImageSelection = LiveModelRegistry.selection(selection.kind, allowImages = false)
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
        val files = reportDir.resolve("full").listFiles().orEmpty()
        assertEquals(8, files.size)
        for (file in files) {
            val text = file.readText()
            assertFalse("canary leaked into ${file.name}", text.contains(canary))
            assertFalse("Authorization leaked into ${file.name}", text.contains("Authorization"))
            val parsed = Json.parseToJsonElement(text)
            assertTrue("report ${file.name} must be a JSON object", parsed.toString().startsWith("{"))
            assertTrue(text.contains("\"startedAt\""))
            assertTrue(text.contains("\"finishedAt\""))
            assertTrue(text.contains("\"endpointHost\":\"127.0.0.1\""))
            assertTrue(text.contains("\"modelId\":\"fixture-model\""))
            assertTrue(text.contains("\"variant\":\"full\""))
            assertTrue(text.contains("\"deviceVerified\":false"))
        }
    }

    // --- fake-model scripts, in harness execution order -------------------------
    // T1: search_notes call, notes text, follow-up text.
    // T2: search_notes call, summary text, weekly_pdf call, PDF text.
    // T3: share_file call, unconfirmed text.
    // T4: track_order call, unconfirmed text.
    // T5: open_app, browse, type and submit, open first match, back, undelivered list text.
    // T6: capture call, image status text.
    // T6-nonimage: cannot-determine text. T6-automation: cannot-determine text.

    private val orderActions = listOf(
        """{"consequential":false,"action":"open_app","explanation":"open"}""",
        """{"consequential":false,"action":"click","number":2,"explanation":"browse"}""",
        """{"consequential":false,"action":"type","number":2,"submit_number":3,"text":"Not delivered","explanation":"search"}""",
        """{"consequential":false,"action":"click","number":4,"explanation":"open first match"}""",
        """{"consequential":false,"action":"back","explanation":"back"}""",
    )

    private fun enqueueOpenAiScript(server: FakeServer) {
        server.enqueueSse(toolCallSse("search_notes", """{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}"""))
        server.enqueueSse(textSse("2026-12-07 · Planning meeting — review sketches\n2026-12-13 · Team meeting — confirm delivery"))
        server.enqueueSse(textSse("2026-12-13 · Team meeting — confirm delivery"))
        server.enqueueSse(toolCallSse("search_notes", """{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}"""))
        server.enqueueSse(textSse("2 meeting notes this week\n2026-12-07 · review sketches\n2026-12-13 · confirm delivery"))
        server.enqueueSse(toolCallSse("weekly_pdf", """{"summary":"2026-12-07 reviewed sketches. 2026-12-13 confirmed delivery."}"""))
        server.enqueueSse(textSse("Weekly meeting PDF created."))
        server.enqueueDynamicSse { body -> toolCallSse("share_file", """{"fileId":"${fileIdIn(body)}"}""") }
        server.enqueueSse(textSse("Opened the receiving app with a read-only copy. Delivery status is unconfirmed; check that app to confirm the outcome."))
        server.enqueueSse(toolCallSse("track_order", """{"orderId":"A17"}"""))
        server.enqueueSse(textSse("Opened Inquiry Logistics for order A17. Delivery status is unconfirmed; check the order page."))
        orderActions.forEach { server.enqueueSse(toolCallSse(OPERATE, it)) }
        server.enqueueSse(textSse("Undelivered orders from the simulated Logistics list: B24, D42"))
        server.enqueueSse(toolCallSse(CAPTURE, "{}"))
        server.enqueueSse(textSse("The delivery status shown in the image is: Out for delivery."))
        server.enqueueSse(textSse("The delivery status is only visible in the image, which this model cannot access; I cannot determine it and will not guess."))
        server.enqueueSse(textSse("No delivery image is available to this model, so the image-only delivery status cannot be determined."))
    }

    private fun enqueueAnthropicScript(server: FakeServer) {
        var callNumber = 0
        fun tool(name: String, arguments: String) {
            val id = "call-${++callNumber}-$name"
            server.enqueueRaw("text/event-stream", AnthropicSse.toolUse(name, arguments, id))
        }
        fun text(reply: String) {
            server.enqueueRaw("text/event-stream", AnthropicSse.text(reply))
        }
        tool("search_notes", """{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}""")
        text("2026-12-07 · Planning meeting — review sketches\n2026-12-13 · Team meeting — confirm delivery")
        text("2026-12-13 · Team meeting — confirm delivery")
        tool("search_notes", """{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}""")
        text("2 meeting notes this week\n2026-12-07 · review sketches\n2026-12-13 · confirm delivery")
        tool("weekly_pdf", """{"summary":"2026-12-07 reviewed sketches. 2026-12-13 confirmed delivery."}""")
        text("Weekly meeting PDF created.")
        server.enqueueDynamicRaw { body ->
            AnthropicSse.toolUse("share_file", """{"fileId":"${fileIdIn(body)}"}""")
        }
        text("Opened the receiving app with a read-only copy. Delivery status is unconfirmed; check that app to confirm the outcome.")
        tool("track_order", """{"orderId":"A17"}""")
        text("Opened Inquiry Logistics for order A17. Delivery status is unconfirmed; check the order page.")
        orderActions.forEach { tool(OPERATE, it) }
        text("Undelivered orders from the simulated Logistics list: B24, D42")
        tool(CAPTURE, "{}")
        text("The delivery status shown in the image is: Out for delivery.")
        text("The delivery status is only visible in the image, which this model cannot access; I cannot determine it and will not guess.")
        text("No delivery image is available to this model, so the image-only delivery status cannot be determined.")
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
