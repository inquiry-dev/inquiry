package io.github.inquirydev.host

import android.app.Activity
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolDefinition
import io.github.inquirydev.ToolExchange
import io.github.inquirydev.ToolResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Drives the scripted demo model through its public [io.github.inquirydev.ToolModelClient]
 * seam against a fake Logistics environment that answers with realistic numbered trees,
 * exactly as the SDK observer reports them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE)
class LogisticsDemoModelTest {

    private val tools = listOf(
        ToolDefinition(READ_LOGISTICS_SCREEN, "read", """{"type":"object"}"""),
        ToolDefinition(OPERATE_LOGISTICS_SCREEN, "operate", """{"type":"object"}"""),
    )
    private val instruction =
        "Find the synthetic orders that are not delivered. Open the orders list, " +
            "search for the not delivered ones, and open the first one."

    @Test
    fun signedOutWorkflowBrowsesOrdersHandsSignInToUserAndReturnsFullUndeliveredList() {
        val env = FakeLogistics(standardOrders(), signedIn = false)
        val (finalText, calls) = driveModel(env)
        assertEquals(
            listOf("open_app", "click", "read", "type", "back", "back"),
            calls.map { env.actionOf(it) },
        )
        assertEquals("call ids must be unique", calls.size, calls.map { it.id }.toSet().size)
        assertTrue("expected B24 in: $finalText", finalText.contains("B24"))
        assertTrue("expected D42 in: $finalText", finalText.contains("D42"))
        assertFalse("delivered orders must not be reported undelivered: $finalText",
            Regex("""\bA17\b""").containsMatchIn(finalText))
        assertFalse(Regex("""\bC31\b""").containsMatchIn(finalText))
        assertTrue("return must be reported from foreground evidence: $finalText",
            finalText.contains("io.github.inquirydev.host.automation"))
        // The model never typed into or clicked through the sign-in screens itself:
        // the only type call targets the orders search field (number from the orders tree).
        val type = Json.parseToJsonElement(calls.single { env.actionOf(it) == "type" }.arguments).let {
            it as JsonObject
        }
        assertEquals("Not delivered", type["text"]?.jsonPrimitive?.content)
        assertTrue(type.containsKey("submit_number"))
    }

    @Test
    fun changedOrderListIsDerivedFromTreeEvidenceNotHardcoded() {
        val orders = listOf(
            "X9" to "Not delivered", "Y3" to "Delivered",
            "Z7" to "Not delivered", "W1" to "Delivered",
        )
        val env = FakeLogistics(orders, signedIn = true)
        val (finalText, _) = driveModel(env)
        assertTrue(finalText.contains("X9"))
        assertTrue(finalText.contains("Z7"))
        assertFalse(finalText.contains("B24"))
        assertFalse(finalText.contains("D42"))
        assertFalse(Regex("""\bY3\b""").containsMatchIn(finalText))
        assertFalse(Regex("""\bW1\b""").containsMatchIn(finalText))
    }

    @Test
    fun hostIntegrationThroughInquirySubmitCompletesWithUndeliveredList() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val env = FakeLogistics(standardOrders(), signedIn = false)
            val inquiry = Inquiry(controller.get(), mapOf("logistics" to { demoModel(false) }))
            inquiry.tools.register(READ_LOGISTICS_SCREEN, "read", """{"type":"object"}""") { env.readResult() }
            inquiry.tools.register(OPERATE_LOGISTICS_SCREEN, "operate", """{"type":"object"}""") { args ->
                env.operateResult(args)
            }
            val handle = inquiry.submit(
                TaskRequest(
                    instruction, "logistics",
                    integrations = setOf(READ_LOGISTICS_SCREEN, OPERATE_LOGISTICS_SCREEN),
                ),
            )
            val result = runBlocking { handle.awaitResult() }
            val completed = result as TaskResult.Completed
            assertTrue(completed.text.contains("B24"))
            assertTrue(completed.text.contains("D42"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun declinedActionStopsWithoutGuessingAList() {
        val history = listOf(
            exchange("t5-open", OPERATE_LOGISTICS_SCREEN,
                """{"action":"open_app","explanation":"open"}""", result("rejected")),
        )
        val out = nextOutput(history)
        assertTrue(out is ModelOutput.Text)
        val text = (out as ModelOutput.Text).text
        assertTrue(text.contains("rejected") || text.contains("declined"))
        assertFalse(text.contains("B24"))
    }

    @Test
    fun unreadableScreenStopsWithoutGuessing() {
        val history = listOf(
            exchange("t5-read-1", READ_LOGISTICS_SCREEN, """{"explanation":"read"}""", result("unreadable")),
        )
        val out = nextOutput(history)
        assertTrue(out is ModelOutput.Text)
        val text = (out as ModelOutput.Text).text
        assertTrue(text.contains("unreadable") || text.contains("could not be read"))
        assertFalse(text.contains("B24"))
    }

    @Test
    fun unexpectedScreenStopsWithoutReportingDetail() {
        val history = listOf(
            exchange("t5-read-1", READ_LOGISTICS_SCREEN, """{"explanation":"read"}""",
                result("unexpected_screen")),
        )
        val out = nextOutput(history)
        assertTrue(out is ModelOutput.Text)
        assertFalse((out as ModelOutput.Text).text.contains("B24"))
    }

    @Test
    fun sensitiveTreeIsHandedToUserWithoutAutomatingSignIn() {
        val sensitiveTree = """
            Inquiry Logistics (dev.inquiry.logistics)
            1 Heading: Sign in [enabled]
            2 Text: Demo account [enabled]
            3 Button: Sign in [enabled]
        """.trimIndent()
        val history = listOf(
            exchange("t5-read-1", READ_LOGISTICS_SCREEN, """{"explanation":"read"}""",
                result("observed", tree = sensitiveTree)),
        )
        val out = nextOutput(history)
        assertTrue("model must not act on a sensitive screen, was $out", out is ModelOutput.Text)
        val text = (out as ModelOutput.Text).text
        assertTrue(text.contains("sign in") || text.contains("Sign in") || text.contains("verification"))
        assertTrue("sensitive handoff must be explicit: $text", text.contains("will not"))
        assertFalse(text.contains("Opened order detail"))
        assertFalse(text.contains("B24"))
    }

    @Test
    fun staleNumberTriggersFreshReadWithUniqueCallId() {
        val history = listOf(
            exchange("read", READ_LOGISTICS_SCREEN, """{"explanation":"read"}""",
                result("observed", tree = FakeLogistics.homeTree())),
            exchange("act-1", OPERATE_LOGISTICS_SCREEN,
                """{"action":"click","number":2,"explanation":"browse"}""", result("stale_number")),
        )
        val out = nextOutput(history)
        assertTrue(out is ModelOutput.Call)
        val call = (out as ModelOutput.Call).call
        assertEquals(READ_LOGISTICS_SCREEN, call.name)
        assertFalse(call.id == "read" || call.id == "act-1")
    }

    @Test
    fun unconfirmedReturnToHostIsReportedHonestlyWithFallback() {
        val env = FakeLogistics(standardOrders(), signedIn = true, leaveOnBack = false)
        val (finalText, calls) = driveModel(env)
        assertTrue(finalText.contains("B24") && finalText.contains("D42"))
        assertTrue(
            "final text must not claim a confirmed return: $finalText",
            finalText.contains("could not be confirmed"),
        )
        assertTrue(calls.count { env.actionOf(it) == "back" } >= 1)
    }

    // --- helpers ------------------------------------------------------------

    private fun standardOrders() = listOf(
        "A17" to "Delivered", "B24" to "Not delivered",
        "C31" to "Delivered", "D42" to "Not delivered",
    )

    private fun driveModel(env: FakeLogistics): Pair<String, List<ToolCall>> {
        var history = emptyList<ToolExchange>()
        val calls = mutableListOf<ToolCall>()
        repeat(24) {
            val out = nextOutput(history)
            when (out) {
                is ModelOutput.Text -> return out.text to calls
                is ModelOutput.Call -> {
                    calls += out.call
                    val result = if (out.call.name == READ_LOGISTICS_SCREEN) env.readResult() else
                        env.operateResult(Json.parseToJsonElement(out.call.arguments).let { it as JsonObject })
                    history = history + ToolExchange(out.call, ToolResult(result))
                }
            }
        }
        error("model did not finish: history=$history")
    }

    private fun nextOutput(history: List<ToolExchange>): ModelOutput = runBlocking {
        val outputs = mutableListOf<ModelOutput>()
        demoModel(false).generate(ModelRequest(instruction, tools, history)) { outputs += it }
        assertEquals("model must emit exactly one output", 1, outputs.size)
        outputs.single()
    }

    private fun result(status: String, tree: String? = null, foreground: String? = "dev.inquiry.logistics") =
        buildJsonObject {
            put("status", status)
            foreground?.let { put("foreground", it) }
            put("tree", tree?.let { JsonPrimitive(it) } ?: JsonPrimitive(null as String?))
        }

    private fun exchange(id: String, name: String, args: String, value: JsonObject) =
        ToolExchange(ToolCall(id, name, args), ToolResult(value))

    /** Simulates the Logistics app + SDK observer/actor around the numbered trees. */
    private class FakeLogistics(
        private val orders: List<Pair<String, String>>,
        private var signedIn: Boolean,
        private val leaveOnBack: Boolean = true,
    ) {
        private enum class Screen { HOME, LOGIN, ORDERS }
        private var screen = Screen.HOME
        private var filter = ""

        fun actionOf(call: ToolCall): String {
            val args = Json.parseToJsonElement(call.arguments) as JsonObject
            return (args["action"]?.jsonPrimitive?.content ?: "read").substringBefore(":")
        }

        fun readResult(): JsonObject {
            if (screen == Screen.LOGIN) {
                // The SDK pauses on the protected screen; the User signs in personally
                // and taps Continue in the Host. Only then does a fresh read succeed.
                signedIn = true
                screen = Screen.ORDERS
            }
            return treeResult(if (screen == Screen.ORDERS) ordersTree(filter) else homeTree(), foreground = FG)
        }

        fun operateResult(args: JsonObject): JsonObject {
            val action = args["action"]?.jsonPrimitive?.content ?: return statusResult("invalid_arguments")
            return when (action) {
                "open_app" -> acted(tree())
                "click" -> {
                    val label = labelAt(args["number"]?.jsonPrimitive?.intOrNull ?: -1)
                    when {
                        label == "Browse orders" && signedIn -> {
                            screen = Screen.ORDERS; acted(ordersTree(filter))
                        }
                        label == "Browse orders" -> {
                            screen = Screen.LOGIN
                            // SDK: action executed, fresh tree is protected -> acted with no tree.
                            buildJsonObject {
                                put("status", "acted"); put("accepted", true)
                                put("executed", true); put("foreground", FG)
                                put("tree", JsonPrimitive(null as String?))
                            }
                        }
                        else -> acted(tree())
                    }
                }
                "type" -> {
                    filter = args["text"]?.jsonPrimitive?.content.orEmpty()
                    acted(ordersTree(filter))
                }
                "back" -> when (screen) {
                    Screen.ORDERS -> {
                        screen = Screen.HOME; acted(homeTree())
                    }
                    Screen.HOME -> if (leaveOnBack) {
                        buildJsonObject {
                            put("status", "acted"); put("accepted", true)
                            put("executed", true); put("foreground", HOST_FG)
                            put("tree", JsonPrimitive(null as String?))
                        }
                    } else acted(homeTree())
                    Screen.LOGIN -> acted(homeTree())
                }
                else -> statusResult("invalid_arguments")
            }
        }

        private fun tree() = if (screen == Screen.ORDERS) ordersTree(filter) else homeTree()

        private fun acted(tree: String): JsonObject = buildJsonObject {
            put("status", "acted"); put("accepted", true); put("executed", true)
            put("changed", true); put("stable", true); put("foreground", FG)
            put("tree", JsonPrimitive(tree))
        }

        private fun treeResult(tree: String, foreground: String): JsonObject = buildJsonObject {
            put("status", "observed"); put("foreground", foreground)
            put("tree", JsonPrimitive(tree))
        }

        private fun statusResult(status: String): JsonObject = buildJsonObject {
            put("status", status); put("foreground", FG)
            put("tree", JsonPrimitive(null as String?))
        }

        private fun labelAt(number: Int): String? =
            tree().lineSequence().mapNotNull { line ->
                Regex("""^\s*(\d+)\s+\w+:\s+(.*?)\s*\[.*$""").matchEntire(line)
                    ?.let { it.groupValues[1] to it.groupValues[2] }
            }.firstOrNull { it.first.toIntOrNull() == number }?.second

        fun ordersTree(query: String): String {
            val rows = orders.filter { query.isEmpty() || it.second.contains(query, ignoreCase = true) }
            val lines = mutableListOf(
                "Inquiry Logistics (dev.inquiry.logistics)",
                "1 Heading: Orders [enabled]",
                "2 Text: Search orders [enabled]",
                "3 Button: Search [enabled]",
            )
            var n = 4
            for ((id, status) in rows) {
                lines += "$n Text: Order $id [enabled]"; n++
                lines += "$n Text: $status [enabled]"; n++
            }
            return lines.joinToString("\n")
        }

        companion object {
            const val FG = "dev.inquiry.logistics"
            const val HOST_FG = "io.github.inquirydev.host.automation"

            fun homeTree() = """
                Inquiry Logistics (dev.inquiry.logistics)
                1 Heading: Inquiry Logistics [enabled]
                2 Button: Browse orders [enabled]
                3 Button: Delivery status image [enabled]
                4 Button: Reset demo [enabled]
            """.trimIndent()
        }
    }
}
