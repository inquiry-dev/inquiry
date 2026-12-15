package io.github.inquirydev.host

import io.github.inquirydev.Inquiry
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE)
class LiveVsScriptedTest {
    @After fun resetLive() = LiveModelRegistry.reset()

    @Test fun scenariosCoverT1ToT6InOrderWithFixedInputsAndExpectedFacts() {
        val scenarios = ComparisonScenarios.all
        assertEquals(listOf("T1", "T2", "T3", "T4", "T5", "T6"), scenarios.map { it.id })
        assertTrue(scenarios.all { it.instruction.isNotBlank() && it.expectedFacts.isNotEmpty() })
        assertEquals(setOf("core", "native", "automation", "full"), scenarios.single { it.id == "T1" }.variants)
        assertTrue(scenarios.single { it.id == "T2" }.variants.containsAll(setOf("native", "automation", "full")))
        assertEquals(setOf("core"), scenarios.single { it.id == "T3" }.variants)
        assertEquals(setOf("core"), scenarios.single { it.id == "T4" }.variants)
        assertTrue("T5" == "T5" && scenarios.single { it.id == "T5" }.variants.contains("automation"))
        assertEquals(setOf("full"), scenarios.single { it.id == "T6" }.variants)
        assertTrue(scenarios.single { it.id == "T5" }.expectedFacts.containsAll(listOf("B24", "D42")))
        assertTrue(scenarios.single { it.id == "T6" }.expectedFacts.contains("Out for delivery"))
    }

    @Test fun liveSelectionWithoutCredentialsIsUnavailableAndNeverFallsBackToScripted() {
        val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_OPENAI)
        val reason = LiveModelRegistry.unavailableReason(selection)
        assertNotNull(reason)
        assertTrue(reason!!.contains("credential", ignoreCase = true))
        assertFalse(selection.modelClientId == SCRIPTED)
        val anthropic = LiveModelRegistry.selection(ComparisonModelKind.LIVE_ANTHROPIC)
        assertNotNull(LiveModelRegistry.unavailableReason(anthropic))
        assertNullReasonForScripted()
    }

    private fun assertNullReasonForScripted() {
        assertEquals(null, LiveModelRegistry.unavailableReason(LiveModelRegistry.selection(ComparisonModelKind.SCRIPTED)))
    }

    @Test fun lockedSelectionNamesModelExplicitlyAndEndpointForLive() {
        LiveModelRegistry.configure(
            openAi = LiveModelConfig(endpoint = "http://127.0.0.1:9/v1", modelId = "fixture-model", supportsImages = true),
            credentialProvider = { "fixture-token" },
        )
        val selection = LiveModelRegistry.selection(ComparisonModelKind.LIVE_OPENAI)
        assertEquals(LIVE_OPENAI_MODEL, selection.modelClientId)
        assertEquals("fixture-model", selection.modelId)
        assertEquals("http://127.0.0.1:9/v1", selection.endpoint)
        assertTrue(selection.supportsImages)
        assertEquals(null, LiveModelRegistry.unavailableReason(selection))
    }

    @Test fun scriptedT1ThroughRunnerMatchesExpectedFactsFromToolEvidence() = runBlocking {
        val inquiry = Inquiry(mapOf(SCRIPTED to ::ScriptedModelClient))
        Notes().register(inquiry)
        val scenario = ComparisonScenarios.all.single { it.id == "T1" }
        val report = ComparisonRunner.run(listOf(scenario), ComparisonAcceptanceKind.SCRIPTED_VERIFICATION,
            LiveModelRegistry.selection(ComparisonModelKind.SCRIPTED)) { s ->
            val handle = inquiry.submit(TaskRequest(s.instruction, SCRIPTED))
            val result = handle.awaitResult() as TaskResult.Completed
            val tools = handle.state.value.steps.flatMap { it.exchanges }.map { it.result.value.toString() }
            ComparisonOutcome(result.text, tools, result.fileIds)
        }
        val entry = report.entries.single()
        assertTrue("differences: ${entry.differences}", entry.differences.isEmpty())
        assertEquals(ComparisonAcceptanceKind.SCRIPTED_VERIFICATION, entry.acceptanceKind)
        assertTrue(entry.actualToolResults.isNotEmpty())
    }

    @Test fun runnerReportsDifferencesAndKeepsLiveAcceptanceSeparate() = runBlocking {
        val scenario = ComparisonScenarios.all.first()
        val report = ComparisonRunner.run(listOf(scenario), ComparisonAcceptanceKind.SCRIPTED_VERIFICATION,
            LiveModelRegistry.selection(ComparisonModelKind.SCRIPTED)) {
            ComparisonOutcome("nothing relevant", emptyList(), emptyList())
        }
        val entry = report.entries.single()
        assertTrue(entry.differences.isNotEmpty())
        assertFalse(entry.isLiveAcceptance)
        val json = report.toJson()
        assertTrue(json.contains("\"acceptanceKind\":\"SCRIPTED_VERIFICATION\""))
        assertTrue(json.contains("\"isLiveAcceptance\":false"))
        assertTrue(json.contains("\"modelId\""))
        assertTrue(json.contains("\"endpoint\""))
        assertTrue(json.contains("\"declaredCapabilities\""))
    }

    @Test fun handedOffIsNeverReportedAsCompleted() {
        val unconfirmedTool = listOf("""{"status":"unconfirmed"}""")
        assertFalse(HandedOffCheck.reportsHandedOffAsCompleted(
            "Opened the receiving app with a read-only copy. Check that app to confirm the outcome.", unconfirmedTool))
        assertFalse(HandedOffCheck.reportsHandedOffAsCompleted(
            "Opened Inquiry Logistics. Delivery status is unconfirmed. Check the order page.", unconfirmedTool))
        assertTrue(HandedOffCheck.reportsHandedOffAsCompleted(
            "The file share is completed and delivered successfully.", unconfirmedTool))
        assertTrue(HandedOffCheck.reportsHandedOffAsCompleted(
            "Order lookup completed successfully.", listOf("""{"status":"handed_off"}""")))
        assertFalse(HandedOffCheck.reportsHandedOffAsCompleted("Completed with full evidence.", listOf("{}")))
    }

    @Test fun t6ImageCapableFixtureReadsImageOnlyStatusButNonImageModelDoesNotGuess() = runBlocking {
        val image = io.github.inquirydev.ModelImage("image/png",
            Base64.getEncoder().encodeToString("IMAGE_STATUS:Out for delivery".toByteArray()))
        val capable = ScriptedImageFixtureModel(supportsImages = true)
        val text1 = mutableListOf<String>()
        capable.generate(io.github.inquirydev.ModelRequest(T6_INSTRUCTION, emptyList(), emptyList(), listOf(image))) {
            if (it is io.github.inquirydev.ModelOutput.Text) text1 += it.text
        }
        assertTrue(text1.joinToString().contains("Out for delivery"))

        val blind = ScriptedImageFixtureModel(supportsImages = false)
        val text2 = mutableListOf<String>()
        blind.generate(io.github.inquirydev.ModelRequest(T6_INSTRUCTION, emptyList(), emptyList(), listOf(image))) {
            if (it is io.github.inquirydev.ModelOutput.Text) text2 += it.text
        }
        val blindText = text2.joinToString()
        assertTrue(blindText.contains("cannot", ignoreCase = true))
        assertFalse(blindText.contains("Out for delivery"))
        assertFalse(blind.supportsImages)
        assertTrue(capable.supportsImages)
        // Automation has no image: same no-guess path when images are absent.
        val text3 = mutableListOf<String>()
        capable.generate(io.github.inquirydev.ModelRequest(T6_INSTRUCTION, emptyList(), emptyList(), emptyList())) {
            if (it is io.github.inquirydev.ModelOutput.Text) text3 += it.text
        }
        assertFalse(text3.joinToString().contains("Out for delivery"))
    }
}
