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
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import org.robolectric.RuntimeEnvironment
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
            listOf("open_app", "click", "read", "type", "click", "back", "back", "back"),
            calls.map { env.actionOf(it) },
        )
        assertEquals("the first undelivered order is opened", listOf("B24"), env.opened)
        assertEquals("call ids must be unique", calls.size, calls.map { it.id }.toSet().size)
        calls.filter { it.name == OPERATE_LOGISTICS_SCREEN }.forEach { call ->
            val arguments = Json.parseToJsonElement(call.arguments) as JsonObject
            assertEquals(call.id, JsonPrimitive(false), arguments["consequential"])
        }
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
        assertEquals(listOf("X9"), env.opened)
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
            val model = demoModel(false)
            val actions = mutableListOf<String>()
            var oldScreensOmitted = false
            val inquiry = Inquiry(controller.get(), mapOf("logistics" to {
                ToolModelClient { request, emit ->
                    oldScreensOmitted = request.history.size > 1 && request.history.dropLast(1).all {
                        it.result.format == ToolResult.Format.ScreenOmitted && it.result.value == null
                    }
                    model.generate(request, emit)
                }
            }))
            inquiry.tools.registerScreen(READ_LOGISTICS_SCREEN, "read", """{"type":"object"}""") { env.readResult() }
            inquiry.tools.registerScreen(OPERATE_LOGISTICS_SCREEN, "operate", """{"type":"object"}""") { args ->
                actions += args.getValue("action").jsonPrimitive.content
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
            assertEquals(listOf("open_app", "click", "type", "click", "back", "back", "back"), actions)
            assertEquals(listOf("B24"), env.opened)
            assertTrue(oldScreensOmitted)
            assertTrue(completed.text.contains("B24"))
            assertTrue(completed.text.contains("D42"))
            assertTrue(completed.text.contains("Returned to the Host app"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    @Config(application = HostApplication::class)
    fun resumeAfterFirstBackReturnsOnceWithTheSavedUndeliveredList() =
        resumeAfter(listOf("open_app", "click", "read", "type", "click", "back", "back"), listOf("back"),
            FakeLogistics.homeTree())

    @Test
    @Config(application = HostApplication::class)
    fun resumeOnTheOrderDetailGoesBackToTheListAndReturns() =
        resumeAfter(listOf("open_app", "click", "read", "type", "click"), listOf("back", "back", "back"), null)

    @Test
    @Config(application = HostApplication::class)
    fun resumeAfterTheDetailBackNeverOpensTheOrderAgain() =
        resumeAfter(listOf("open_app", "click", "read", "type", "click", "back"), listOf("back", "back"), null)

    /** Interrupts after [through], restarts, and expects exactly [remaining] to follow. */
    private fun resumeAfter(through: List<String>, remaining: List<String>, lastTree: String?) = runBlocking {
        val host = RuntimeEnvironment.getApplication() as HostApplication
        suspend fun snapshot(env: FakeLogistics, directory: String): String {
            val records = host.noBackupFilesDir.resolve(directory)
            val afterBack = CompletableDeferred<ModelRequest>()
            val original = Inquiry(mapOf("logistics" to {
                val model = demoModel(false)
                ToolModelClient { request, emit ->
                    if (env.actions == through) {
                        afterBack.complete(request)
                        awaitCancellation()
                    }
                    model.generate(request, emit)
                }
            }), records)
            env.installScreens(original)
            val task = original.submit(TaskRequest(instruction, "logistics",
                integrations = setOf(READ_LOGISTICS_SCREEN, OPERATE_LOGISTICS_SCREEN)))
            try {
                val history = withTimeout(10_000) { afterBack.await() }.history
                lastTree?.let {
                    assertEquals(it, (history.last().result.value as JsonObject).getValue("tree").jsonPrimitive.content)
                }
                assertTrue(history.dropLast(1).all {
                    it.result.format == ToolResult.Format.ScreenOmitted && it.result.value == null
                })
                assertTrue(records.copyRecursively(host.noBackupFilesDir.resolve("tasks")))
                return task.id
            } finally {
                original.cancel(task.id)
                task.awaitResult()
            }
        }

        // Identical calls and home screens, but different orders in the omitted trees.
        val standard = FakeLogistics(standardOrders(), signedIn = false)
        val changed = FakeLogistics(listOf("X9" to "Not delivered", "Y3" to "Delivered"), signedIn = false)
        val first = snapshot(standard, "before-restart")
        val second = snapshot(changed, "other-restart")
        host.onCreate()
        assertEquals(setOf(first, second), host.inquiry.awaitingResume().map { it.id }.toSet())

        suspend fun resume(id: String, env: FakeLogistics): String {
            env.installScreens(host.inquiry)
            assertTrue(checkNotNull(host.inquiry.get(id)).state.value.isInterrupted)
            assertEquals(through, env.actions)
            val resumed = checkNotNull(host.inquiry.resume(id))
            val result = withTimeout(10_000) { resumed.awaitResult() } as TaskResult.Completed
            assertEquals(result.text, through + remaining, env.actions)
            assertTrue(result.text, result.text.contains("Returned to the Host app"))
            return result.text
        }
        val firstText = resume(first, standard)
        assertTrue(firstText, firstText.contains("B24, D42"))
        assertFalse(firstText, firstText.contains("X9"))
        val secondText = resume(second, changed)
        assertTrue(secondText, secondText.contains("X9"))
        assertFalse(secondText, secondText.contains("B24") || secondText.contains("D42") || secondText.contains("Y3"))
    }

    @Test
    fun staleNumberOnTheDetailClickReadsAgainAndClicksTheFirstUndeliveredOrder() {
        val stale = completeHistoryUpToSearch() + exchange("t5-detail", OPERATE_LOGISTICS_SCREEN,
            """{"action":"click","consequential":false,"number":4,"explanation":"open"}""", result("stale_number"))
        val read = (nextOutput(stale) as ModelOutput.Call).call
        assertEquals(READ_LOGISTICS_SCREEN, read.name)
        val next = nextOutput(stale + exchange(read.id, read.name, read.arguments,
            result("observed", tree = filteredOrdersTree())))
        val arguments = (next as ModelOutput.Call).call.arguments
        assertTrue(arguments, arguments.contains(""""action":"click"""") && arguments.contains(""""number":4"""))
    }

    @Test
    @Config(application = HostApplication::class)
    fun aStaleBackFromTheDetailIsReadAgainBeforeBack() = staleBack(attempt = 1,
        listOf("open_app", "click", "type", "click", "back", "read", "back", "back", "back"))

    @Test
    @Config(application = HostApplication::class)
    fun aStaleBackFromTheListOnTheWayOutIsReadAgain() = staleBack(attempt = 2,
        listOf("open_app", "click", "type", "click", "back", "back", "read", "back", "back"))

    @Test
    @Config(application = HostApplication::class)
    fun aStaleBackFromHomeOnTheWayOutIsReadAgainWithoutBrowsingAgain() = staleBack(attempt = 3,
        listOf("open_app", "click", "type", "click", "back", "back", "back", "read", "back"))

    /** The SDK refuses the Back number [attempt] as stale; older screens are omitted as on a device. */
    private fun staleBack(attempt: Int, expected: List<String>) = runBlocking {
        val host = RuntimeEnvironment.getApplication() as HostApplication
        host.onCreate()
        val env = FakeLogistics(standardOrders(), signedIn = true, staleBack = attempt)
        val model = demoModel(false)
        val inquiry = Inquiry(mapOf("logistics" to { model }), host.noBackupFilesDir.resolve("stale$attempt"))
        env.installScreens(inquiry)
        val handle = inquiry.submit(TaskRequest(instruction, "logistics",
            integrations = setOf(READ_LOGISTICS_SCREEN, OPERATE_LOGISTICS_SCREEN)))
        val result = withTimeout(10_000) { handle.awaitResult() } as TaskResult.Completed
        assertEquals(result.text, expected, env.actions)
        assertTrue(result.text, result.text.contains("B24, D42"))
        assertTrue(result.text, result.text.contains("Returned to the Host app"))
    }

    @Test
    fun aStaleBackOnTheWayOutAsksForAFreshRead() {
        val out = nextOutput(completeHistoryThroughDetail() + backExchange(
            buildJsonObject { put("status", "stale_number"); put("executed", false) }))
        assertEquals(READ_LOGISTICS_SCREEN, (out as? ModelOutput.Call)?.call?.name)
    }

    @Test
    fun anUnexpectedOrderDetailStopsWithoutBack() {
        val out = nextOutput(completeHistoryUpToSearch() + exchange("t5-detail", OPERATE_LOGISTICS_SCREEN,
            """{"action":"click","consequential":false,"number":4,"explanation":"open"}""",
            result("acted", tree = detailTree("D42"))))
        assertTrue("was $out", out is ModelOutput.Text)
    }

    @Test
    fun aDetailBackThatLeavesLogisticsStopsWithTheListAndNoFurtherBack() {
        val out = nextOutput(completeHistoryUpToSearch() + detailClick() + backExchange(
            returnResult("acted", foreground = "unknown"), id = "t5-detail-back"))
        assertNoFurtherCallWithManualFallback(out)
        assertTrue((out as ModelOutput.Text).text.contains("B24, D42"))
    }

    @Test
    fun declinedActionStopsWithoutGuessingAList() {
        val history = listOf(
            exchange("t5-open", OPERATE_LOGISTICS_SCREEN,
                """{"action":"open_app","consequential":false,"explanation":"open"}""", result("rejected")),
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
    fun restartedReadAndUnexecutedActionBothNeedAFreshReadAfterHandoff() = runBlocking {
        for (tool in listOf(READ_LOGISTICS_SCREEN, OPERATE_LOGISTICS_SCREEN)) {
            val before = exchange("read", tool, "{}", buildJsonObject {
                put("status", "handoff_completed")
                put("handoff", "completed")
                put("target", "dev.inquiry.logistics")
                put("executed", false)
                put("launched", false)
                put("foreground", "unknown")
                put("tree", JsonPrimitive(null as String?))
            })
            val outputs = mutableListOf<ModelOutput>()
            val request = ModelRequest(
                if (tool == READ_LOGISTICS_SCREEN) "Read the current synthetic logistics screen." else instruction,
                tools, listOf(before),
            )
            demoModel(false).generate(request) { outputs += it }
            val next = outputs.single()
            assertTrue("Expected a fresh read after $tool, got $next", next is ModelOutput.Call)
            val call = (next as ModelOutput.Call).call
            assertEquals(READ_LOGISTICS_SCREEN, call.name)
            assertFalse(call.id == before.call.id)
        }
    }

    @Test
    fun launchedHandoffCompletedTriggersFreshReadNotTerminalWaiting() {
        // Actual SDK payload shape for a launched-only open_app whose handoff the
        // User completed: handoff=completed must continue with a fresh safe read,
        // never a second open_app launch and never a terminal waiting stop.
        fun launchedResult(status: String, handoff: String?) = buildJsonObject {
            put("status", status)
            put("executed", false)
            put("launched", true)
            handoff?.let { put("handoff", it) }
            put("foreground", "unknown")
            put("action", "OPEN_APP")
            put("tree", JsonPrimitive(null as String?))
        }
        val completed = nextOutput(listOf(
            exchange("t5-open-1", OPERATE_LOGISTICS_SCREEN,
                """{"action":"open_app","consequential":false,"explanation":"open"}""",
                launchedResult("launched", "completed")),
        ))
        assertTrue("completed launched handoff must trigger a fresh read, was $completed",
            completed is ModelOutput.Call)
        val call = (completed as ModelOutput.Call).call
        assertEquals(READ_LOGISTICS_SCREEN, call.name)
        assertFalse(call.id == "t5-open-1")

        val observed = nextOutput(listOf(
            exchange("t5-open-1", OPERATE_LOGISTICS_SCREEN,
                """{"action":"open_app","consequential":false,"explanation":"open"}""",
                launchedResult("observed", "completed")),
        ))
        assertTrue("observed launched handoff must trigger a fresh read, was $observed",
            observed is ModelOutput.Call)
        assertEquals(READ_LOGISTICS_SCREEN, (observed as ModelOutput.Call).call.name)

        // A genuinely still-waiting payload (no completed handoff) stays terminal.
        val waiting = nextOutput(listOf(
            exchange("t5-open-1", OPERATE_LOGISTICS_SCREEN,
                """{"action":"open_app","consequential":false,"explanation":"open"}""",
                launchedResult("waiting_for_user", null)),
        ))
        assertTrue("still-waiting must not automate, was $waiting", waiting is ModelOutput.Text)
    }

    @Test
    fun staleNumberTriggersFreshReadWithUniqueCallId() {
        val history = listOf(
            exchange("read", READ_LOGISTICS_SCREEN, """{"explanation":"read"}""",
                result("observed", tree = FakeLogistics.homeTree())),
            exchange("act-1", OPERATE_LOGISTICS_SCREEN,
                """{"action":"click","consequential":false,"number":2,"explanation":"browse"}""", result("stale_number")),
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

    // What the SDK reports when the second Back lands on the Home app: no tree, no Host claim.
    @Test
    fun secondBackThatLandsOnHomeEndsWithTheListAndManualReturn() {
        val firstBack = backExchange(returnResult("acted", tree = FakeLogistics.homeTree()))
        val secondBack = backExchange(returnResult("acted", foreground = "unknown"), id = "t5-back-2")
        val out = nextOutput(completeHistoryThroughDetail() + firstBack + secondBack)
        assertNoFurtherCallWithManualFallback(out)
        val text = (out as ModelOutput.Text).text
        assertTrue(text, text.contains("B24, D42"))
        assertTrue(text, text.contains("The list is complete."))
        assertTrue(text, text.contains("could not confirm the return to the Host app"))
        assertTrue(text, text.contains("Open the Inquiry Logistics Reader yourself"))
    }

    @Test
    fun secondBackRequiresPositiveLogisticsHomeEvidenceFromFirstBack() {
        val out = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult("acted", tree = FakeLogistics.homeTree(), foreground = "dev.inquiry.logistics"),
        ))
        assertTrue("positive home evidence must permit one more Back, was $out", out is ModelOutput.Call)
        val call = (out as ModelOutput.Call).call
        assertEquals(OPERATE_LOGISTICS_SCREEN, call.name)
        assertTrue(call.arguments.contains(""""action":"back""""))
        assertFalse(call.id == "t5-back-1")
    }

    @Test
    fun noSecondBackWhenFirstBackForegroundIsUncertainOrMissing() {
        val missing = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult("acted", tree = null, foreground = null),
        ))
        assertNoFurtherCallWithManualFallback(missing)
        val other = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult("acted", tree = FakeLogistics.homeTree(), foreground = "com.example.other"),
        ))
        assertNoFurtherCallWithManualFallback(other)
    }

    @Test
    fun noSecondBackWhenFirstBackStillShowsLogisticsOrdersOrUnknownTree() {
        val env = FakeLogistics(standardOrders(), signedIn = true)
        val orders = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult("acted", tree = env.ordersTree(""), foreground = "dev.inquiry.logistics"),
        ))
        assertNoFurtherCallWithManualFallback(orders)
        val noTree = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult("acted", tree = null, foreground = "dev.inquiry.logistics"),
        ))
        assertNoFurtherCallWithManualFallback(noTree)
    }

    @Test
    fun noActionAfterWaitingDeclinedCancelledOrFailedBackTransition() {
        for (status in listOf("waiting_for_user", "rejected", "cancelled", "failed", "unreadable", "unexpected_screen", "unsupported")) {
            val out = nextOutput(completeHistoryThroughDetail() + backExchange(
                returnResult(status, tree = FakeLogistics.homeTree(), foreground = "dev.inquiry.logistics"),
            ))
            assertTrue("status=$status must not trigger further action, was $out", out is ModelOutput.Text)
            val text = (out as ModelOutput.Text).text
            assertTrue("status=$status text must keep a manual fallback: $text",
                text.contains("could not be confirmed") || text.contains("User") ||
                    text.contains("rejected") || text.contains("cancelled") || text.contains("stopped"))
        }
    }

    @Test
    fun aBackFromTheDetailThatNeverRanIsNotReportedAsAMissingList() {
        for ((status, word) in listOf("cancelled" to "was cancelled", "rejected" to "was declined by the User")) {
            val out = nextOutput(completeHistoryUpToSearch() + detailClick() +
                backExchange(returnResult(status, tree = null), id = "t5-detail-back"))
            val text = (out as ModelOutput.Text).text
            assertTrue(text, text.contains("B24, D42"))
            assertTrue(text, text.contains("Back to the orders list $word"))
            assertFalse(text, text.contains("did not show the orders list"))
        }
    }

    @Test
    fun noSecondBackOnSensitiveOrWrongPackageHomeTreeAfterFirstBack() {
        val sensitive = """
            Inquiry Logistics (dev.inquiry.logistics)
            1 Heading: Sign in [enabled]
            2 Text: Demo account [enabled]
            3 Button: Sign in [enabled]
        """.trimIndent()
        val sensitiveOut = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult("acted", tree = sensitive, foreground = "dev.inquiry.logistics"),
        ))
        assertTrue("sensitive tree must not be acted on, was $sensitiveOut", sensitiveOut is ModelOutput.Text)
        val wrongPackage = FakeLogistics.homeTree().replace("(dev.inquiry.logistics)", "(com.example.fake)")
        val wrongOut = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult("acted", tree = wrongPackage, foreground = "dev.inquiry.logistics"),
        ))
        assertNoFurtherCallWithManualFallback(wrongOut)
        val mismatched = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult("acted", tree = FakeLogistics.homeTree(), foreground = "com.example.fake"),
        ))
        assertNoFurtherCallWithManualFallback(mismatched)
    }

    @Test
    fun noSecondBackWhenFirstBackMetadataIsMissingOrContradictory() {
        val missingAccepted = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult("acted", tree = FakeLogistics.homeTree(), foreground = "dev.inquiry.logistics",
                accepted = null, executed = null),
        ))
        assertNoFurtherCallWithManualFallback(missingAccepted)
        val refused = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult("acted", tree = FakeLogistics.homeTree(), foreground = "dev.inquiry.logistics",
                accepted = false, executed = false),
        ))
        assertNoFurtherCallWithManualFallback(refused)
        val gapInNumbers = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult("acted", tree = FakeLogistics.homeTree().replace("3 Button:", "9 Button:"),
                foreground = "dev.inquiry.logistics"),
        ))
        assertNoFurtherCallWithManualFallback(gapInNumbers)
    }

    @Test
    fun confirmedHostReturnRequiresSuccessfulActedEvidenceNotJustHostForegroundString() {
        val missingStatus = nextOutput(completeHistoryThroughDetail() + backExchange(
            returnResult(null, tree = null, foreground = "io.github.inquirydev.host.automation"),
        ) + backExchange(
            // second back exchange is appended below by rebuilding history; see helper use
            returnResult(null, tree = null, foreground = "io.github.inquirydev.host.automation"),
            id = "t5-back-2",
        ))
        assertTrue(missingStatus is ModelOutput.Text)
        assertFalse("missing metadata must not claim a confirmed return: $missingStatus",
            (missingStatus as ModelOutput.Text).text.contains("Returned to the Host app"))
        assertTrue(missingStatus.text.contains("could not be confirmed"))

        val waiting = nextOutput(completeHistoryThroughDetail() + listOf(
            backExchange(returnResult("acted", tree = FakeLogistics.homeTree(), foreground = "dev.inquiry.logistics")),
            backExchange(returnResult("waiting_for_user", foreground = "io.github.inquirydev.host.automation"), id = "t5-back-2"),
        ))
        assertTrue(waiting is ModelOutput.Text)
        assertFalse("waiting_for_user must not claim a confirmed return: $waiting",
            (waiting as ModelOutput.Text).text.contains("Returned to the Host app"))
    }

    @Test
    fun positiveSecondBackResultConfirmsHostReturnWithCompleteList() {
        val history = completeHistoryThroughDetail() + listOf(
            backExchange(returnResult("acted", tree = FakeLogistics.homeTree(), foreground = "dev.inquiry.logistics")),
            backExchange(returnResult("acted", tree = null, foreground = "io.github.inquirydev.host.automation"), id = "t5-back-2"),
        )
        val out = nextOutput(history)
        assertTrue(out is ModelOutput.Text)
        val text = (out as ModelOutput.Text).text
        assertTrue(text.contains("Returned to the Host app"))
        assertTrue(text.contains("B24") && text.contains("D42"))
    }

    @Test
    fun noThirdBackAfterSecondBackStillInLogistics() {
        val history = completeHistoryThroughDetail() + listOf(
            backExchange(returnResult("acted", tree = FakeLogistics.homeTree(), foreground = "dev.inquiry.logistics")),
            backExchange(returnResult("acted", tree = FakeLogistics.homeTree(), foreground = "dev.inquiry.logistics"), id = "t5-back-2"),
        )
        assertNoFurtherCallWithManualFallback(nextOutput(history))
    }

    @Test
    fun malformedFilteredRowBlocksListClaimAndBack() {
        val malformedFiltered = """
            Inquiry Logistics (dev.inquiry.logistics)
            1 Heading: Orders [enabled]
            2 Text: Search orders [enabled]
            3 Button: Search [enabled]
            4 Text: Order B24 [enabled]
            5 Text: Not delivered [enabled]
            6 Text: Order D42
            7 Text: Not delivered [enabled]
        """.trimIndent()
        val history = listOf(
            exchange("t5-open-1", OPERATE_LOGISTICS_SCREEN, """{"action":"open_app","consequential":false,"explanation":"open"}""",
                result("acted", tree = FakeLogistics.homeTree())),
            exchange("t5-click-1", OPERATE_LOGISTICS_SCREEN, """{"action":"click","consequential":false,"number":2,"explanation":"browse"}""",
                result("acted", tree = mixedOrdersTree())),
            exchange("t5-type-1", OPERATE_LOGISTICS_SCREEN,
                """{"action":"type","consequential":false,"number":2,"submit_number":3,"text":"Not delivered","explanation":"search"}""",
                result("acted", tree = malformedFiltered)),
        )
        val out = nextOutput(history)
        assertTrue("malformed filtered rows must not trigger Back, was $out", out is ModelOutput.Text)
        val text = (out as ModelOutput.Text).text
        assertFalse("no list may be claimed from malformed later rows: $text", text.contains("B24"))
        assertFalse(text.contains("D42"))
    }

    @Test
    fun missingOrIncompleteLaterFilteredRowsBlockListClaim() {
        val missingRowFiltered = """
            Inquiry Logistics (dev.inquiry.logistics)
            1 Heading: Orders [enabled]
            2 Text: Search orders [enabled]
            3 Button: Search [enabled]
            4 Text: Order B24 [enabled]
            5 Text: Not delivered [enabled]
        """.trimIndent()
        val truncatedFiltered = """
            Inquiry Logistics (dev.inquiry.logistics)
            1 Heading: Orders [enabled]
            2 Text: Search orders [enabled]
            3 Button: Search [enabled]
            4 Text: Order B24 [enabled]
            5 Text: Not delivered [enabled]
            6 Text: Order D42 [enabled]
        """.trimIndent()
        for (filtered in listOf(missingRowFiltered, truncatedFiltered)) {
            val history = listOf(
                exchange("t5-open-1", OPERATE_LOGISTICS_SCREEN, """{"action":"open_app","consequential":false,"explanation":"open"}""",
                    result("acted", tree = FakeLogistics.homeTree())),
                exchange("t5-click-1", OPERATE_LOGISTICS_SCREEN, """{"action":"click","consequential":false,"number":2,"explanation":"browse"}""",
                    result("acted", tree = mixedOrdersTree())),
                exchange("t5-type-1", OPERATE_LOGISTICS_SCREEN,
                    """{"action":"type","consequential":false,"number":2,"submit_number":3,"text":"Not delivered","explanation":"search"}""",
                    result("acted", tree = filtered)),
            )
            val out = nextOutput(history)
            assertTrue("missing/truncated filtered rows must not trigger Back, was $out", out is ModelOutput.Text)
            val text = (out as ModelOutput.Text).text
            assertFalse("no complete list may be claimed: $text", text.contains("B24"))
            assertFalse(text.contains("D42"))
        }
    }

    @Test
    fun conflictingMixedAndFilteredListsReportNoList() {
        val filteredOther = """
            Inquiry Logistics (dev.inquiry.logistics)
            1 Heading: Orders [enabled]
            2 Text: Search orders [enabled]
            3 Button: Search [enabled]
            4 Text: Order A17 [enabled]
            5 Text: Not delivered [enabled]
        """.trimIndent()
        val history = listOf(
            exchange("t5-click-1", OPERATE_LOGISTICS_SCREEN, """{"action":"click","consequential":false,"number":2,"explanation":"browse"}""",
                result("acted", tree = mixedOrdersTree())),
            exchange("t5-type-1", OPERATE_LOGISTICS_SCREEN,
                """{"action":"type","consequential":false,"number":2,"submit_number":3,"text":"Not delivered","explanation":"search"}""",
                result("acted", tree = filteredOther)),
        )
        val out = nextOutput(history)
        assertTrue(out is ModelOutput.Text)
        val text = (out as ModelOutput.Text).text
        assertFalse(text.contains("B24"))
        assertFalse(text.contains("A17"))
    }

    // --- helpers ------------------------------------------------------------

    private fun assertNoFurtherCallWithManualFallback(out: ModelOutput) {
        assertTrue("must not trigger further action, was $out", out is ModelOutput.Text)
        val text = (out as ModelOutput.Text).text
        assertTrue("must keep explicit manual fallback: $text",
            text.contains("could not be confirmed") || text.contains("yourself"))
        assertFalse("must not claim a confirmed return: $text", text.contains("Returned to the Host app"))
    }

    private fun returnResult(
        status: String?,
        tree: String? = null,
        foreground: String? = "dev.inquiry.logistics",
        accepted: Boolean? = true,
        executed: Boolean? = true,
    ): JsonObject = buildJsonObject {
        status?.let { put("status", it) }
        accepted?.let { put("accepted", it) }
        executed?.let { put("executed", it) }
        foreground?.let { put("foreground", it) }
        tree?.let { put("tree", JsonPrimitive(it)) }
    }

    private fun backExchange(value: JsonObject, id: String = "t5-back-1") =
        exchange(id, OPERATE_LOGISTICS_SCREEN, """{"action":"back","consequential":false,"explanation":"back"}""", value)

    private fun completeHistoryUpToSearch(): List<ToolExchange> = listOf(
        exchange("t5-open-1", OPERATE_LOGISTICS_SCREEN, """{"action":"open_app","consequential":false,"explanation":"open"}""",
            result("acted", tree = FakeLogistics.homeTree())),
        exchange("t5-click-1", OPERATE_LOGISTICS_SCREEN, """{"action":"click","consequential":false,"number":2,"explanation":"browse"}""",
            result("acted", tree = mixedOrdersTree())),
        exchange("t5-type-1", OPERATE_LOGISTICS_SCREEN,
            """{"action":"type","consequential":false,"number":2,"submit_number":3,"text":"Not delivered","explanation":"search"}""",
            result("acted", tree = filteredOrdersTree())),
    )

    private fun detailTree(id: String) = """
        Inquiry Logistics (dev.inquiry.logistics)
        1 Heading: Order $id [enabled]
        2 Text: Not delivered [enabled]
    """.trimIndent()

    private fun detailClick() = exchange("t5-detail", OPERATE_LOGISTICS_SCREEN,
        """{"action":"click","consequential":false,"number":4,"explanation":"open"}""",
        result("acted", tree = detailTree("B24")))

    private fun completeHistoryThroughDetail() = completeHistoryUpToSearch() + detailClick() +
        backExchange(returnResult("acted", tree = filteredOrdersTree()), id = "t5-detail-back")

    private fun mixedOrdersTree() = """
        Inquiry Logistics (dev.inquiry.logistics)
        1 Heading: Orders [enabled]
        2 Text: Search orders [enabled]
        3 Button: Search [enabled]
        4 Text: Order A17 [enabled]
        5 Text: Delivered [enabled]
        6 Text: Order B24 [enabled]
        7 Text: Not delivered [enabled]
        8 Text: Order C31 [enabled]
        9 Text: Delivered [enabled]
        10 Text: Order D42 [enabled]
        11 Text: Not delivered [enabled]
    """.trimIndent()

    private fun filteredOrdersTree() = """
        Inquiry Logistics (dev.inquiry.logistics)
        1 Heading: Orders [enabled]
        2 Text: Search orders [enabled]
        3 Button: Search [enabled]
        4 Text: Order B24 [enabled]
        5 Text: Not delivered [enabled]
        6 Text: Order D42 [enabled]
        7 Text: Not delivered [enabled]
    """.trimIndent()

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
        private val staleBack: Int = 0,
    ) {
        private var backs = 0
        private enum class Screen { HOME, LOGIN, ORDERS, DETAIL }
        val opened = mutableListOf<String>()
        private var screen = Screen.HOME
        private var filter = ""

        val actions = mutableListOf<String>()

        fun installScreens(inquiry: Inquiry) {
            inquiry.tools.remove(READ_LOGISTICS_SCREEN)
            inquiry.tools.remove(OPERATE_LOGISTICS_SCREEN)
            inquiry.tools.registerScreen(READ_LOGISTICS_SCREEN, "read", "{}") {
                actions += "read"
                readResult()
            }
            inquiry.tools.registerScreen(OPERATE_LOGISTICS_SCREEN, "operate", "{}") { args ->
                actions += args.getValue("action").jsonPrimitive.content
                operateResult(args)
            }
        }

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
            return buildJsonObject {
                put("status", "observed"); put("app", FG)
                put("tree", JsonPrimitive(tree()))
            }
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
                        screen == Screen.ORDERS && label?.startsWith("Order ") == true -> {
                            screen = Screen.DETAIL
                            opened += label.removePrefix("Order ")
                            acted(tree())
                        }
                        else -> acted(tree())
                    }
                }
                "type" -> {
                    filter = args["text"]?.jsonPrimitive?.content.orEmpty()
                    acted(ordersTree(filter))
                }
                "back" -> if (++backs == staleBack) buildJsonObject {
                    put("status", "stale_number"); put("executed", false); put("foreground", FG)
                } else when (screen) {
                    Screen.DETAIL -> {
                        screen = Screen.ORDERS; acted(ordersTree(filter))
                    }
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

        private fun tree() = when (screen) {
            Screen.ORDERS -> ordersTree(filter)
            Screen.DETAIL -> "Inquiry Logistics (dev.inquiry.logistics)\n1 Heading: Order ${opened.last()} [enabled]\n" +
                "2 Text: ${orders.first { it.first == opened.last() }.second} [enabled]"
            else -> homeTree()
        }

        private fun acted(tree: String): JsonObject = buildJsonObject {
            put("status", "acted"); put("accepted", true); put("executed", true)
            put("changed", true); put("stable", true); put("foreground", FG)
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
