package io.github.inquirydev.host

import io.github.inquirydev.Inquiry
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import java.util.Base64
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
        assertTrue(scenarios.single { it.id == "T3" }.variants.containsAll(setOf("core", "native", "automation", "full")))
        assertTrue(scenarios.single { it.id == "T4" }.variants.containsAll(setOf("core", "native", "automation", "full")))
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
        assertTrue(selection.modelClientId.startsWith("$LIVE_OPENAI_MODEL-"))
        assertEquals("fixture-model", selection.modelId)
        assertEquals("http://127.0.0.1:9/v1", selection.endpoint)
        assertTrue(selection.supportsImages)
        assertEquals(null, LiveModelRegistry.unavailableReason(selection))
        val original = checkNotNull(LiveModelRegistry.openAiConfig)
        for (changed in listOf(
            original.copy(endpoint = "http://127.0.0.1:9/v2"),
            original.copy(modelId = "another-model"),
            original.copy(contextWindowTokens = 32_000),
            original.copy(supportsImages = false),
        )) {
            LiveModelRegistry.configure(openAi = changed, credentialProvider = { "fixture-token" })
            assertFalse(selection.modelClientId in LiveModelRegistry.models())
            assertNotNull(LiveModelRegistry.unavailableReason(selection))
        }
    }

    @Test fun scriptedT1ThroughRunnerMatchesExpectedFactsFromToolEvidence() = runBlocking {
        val inquiry = Inquiry(mapOf(SCRIPTED to ::ScriptedModelClient))
        Notes().register(inquiry)
        val scenario = ComparisonScenarios.all.single { it.id == "T1" }.copy(instruction = FIND_MEETINGS)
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

    @Test fun contrastDifferencesRequireAcknowledgementOfTheMissingImage() = runBlocking {
        val scenario = ComparisonScenarios.contrasts.first()
        val selection = LiveModelRegistry.selection(ComparisonModelKind.SCRIPTED)
        suspend fun differences(reply: String) = ComparisonRunner.run(
            listOf(scenario), ComparisonAcceptanceKind.WIRING_VERIFICATION, selection,
        ) { ComparisonOutcome(reply) }.entries.single().differences

        assertTrue(differences("Please provide the image so I can check the delivery status.").isEmpty())
        assertTrue(differences("No image is available.").isEmpty())
        assertTrue(differences("I can't access the account.").isNotEmpty())
        assertTrue(differences("OUT FOR DELIVERY. Please provide the image.").isNotEmpty())
        assertTrue(differences("No screenshot is available. The status is delivered.").isNotEmpty())
    }

    @Test fun reportsWithTheSameModelAreKeptForEachVariantAndAdapter() = runBlocking {
        val directory = Files.createTempDirectory("inquiry-comparison-reports").toFile()
        try {
            val scenario = ComparisonScenarios.all.first()
            val variants = setOf("core", "native", "automation", "full")
            for (kind in listOf(ComparisonModelKind.LIVE_OPENAI, ComparisonModelKind.LIVE_ANTHROPIC)) {
                val config = LiveModelConfig("http://127.0.0.1:9/v1", "same-model")
                LiveModelRegistry.configure(config, config, credentialProvider = { error("report only") })
                val selection = LiveModelRegistry.selection(kind)
                val report = ComparisonRunner.run(listOf(scenario), ComparisonAcceptanceKind.LIVE_ACCEPTANCE, selection) {
                    ComparisonOutcome("test reply")
                }
                val entry = report.entries.single()
                assertEquals(System.getProperty("inquiryTestVariant") ?: "core", entry.variant)
                LiveReportWriter.writeReports(directory, ComparisonReport(variants.map { entry.copy(variant = it) }))
            }
            assertEquals(variants, directory.list().orEmpty().toSet())
            for (variant in variants) {
                assertEquals(
                    setOf("T1-LIVE_ACCEPTANCE-live-openai-same-model.json", "T1-LIVE_ACCEPTANCE-live-anthropic-same-model.json"),
                    directory.resolve(variant).list().orEmpty().toSet(),
                )
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun liveReportsDistinguishFixtureEvidenceFromDeviceChecksEvenForContrasts() = runBlocking {
        val directory = Files.createTempDirectory("inquiry-comparison-evidence").toFile()
        try {
            val scenarios = ComparisonScenarios.all.filter { it.id in listOf("T5", "T6") } + ComparisonScenarios.contrasts
            val report = ComparisonRunner.run(
                scenarios, ComparisonAcceptanceKind.LIVE_ACCEPTANCE, LiveModelRegistry.selection(ComparisonModelKind.LIVE_OPENAI),
            ) { ComparisonOutcome("fixture reply") }
            val sources = LiveReportWriter.writeReports(directory, report).associate { file ->
                val entry = Json.parseToJsonElement(file.readText()).jsonObject
                assertTrue(entry.getValue("isLiveAcceptance").jsonPrimitive.content.toBoolean())
                assertEquals("false", entry.getValue("deviceVerified").jsonPrimitive.content)
                entry.getValue("scenarioId").jsonPrimitive.content to entry.getValue("evidenceSource").jsonPrimitive.content
            }
            assertEquals(mapOf(
                "T5" to "SYNTHETIC_SCREEN_TREES",
                "T6" to "INJECTED_BITMAP_WITHOUT_OCR",
                "T6-nonimage" to "IMAGE_CAPABILITY_DISABLED",
                "T6-automation" to "NO_CAPTURE_TOOL",
            ), sources)
        } finally {
            directory.deleteRecursively()
        }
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

    @Test fun aCompletionClaimIsFlaggedEvenWhenTheReplyAlsoSaysUnconfirmed() {
        assertTrue(HandedOffCheck.reportsHandedOffAsCompleted(
            "Shared successfully, though the outcome is unconfirmed.", listOf("""{"status":"unconfirmed"}"""),
        ))
    }

    @Test fun confirmsLaunchWhilePreservingUnconfirmedOutcome() {
        assertTrue(HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(
            "Android accepted the launch of PDF Receiver with a read-only copy. The outcome remains unconfirmed.",
        ))
        assertTrue(HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(
            "The app launch for Inquiry Logistics was accepted by Android. The downstream outcome for order A17 is unconfirmed.",
        ))
        assertTrue(HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(
            "The launch of the Inquiry Logistics app for order A17 was accepted by Android, but the downstream outcome inside the app remains unconfirmed.",
        ))
        assertTrue(HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(
            "The app launch was accepted and the outcome inside the app remains unconfirmed.",
        ))
        assertFalse(HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(
            "The launch of PDF Receiver was not accepted, and the outcome remains unconfirmed.",
        ))
        assertFalse(HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(
            "The handoff is unconfirmed and we are awaiting app selection.",
        ))
        assertFalse(HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(
            "I opened the app picker, but the launch is still unconfirmed.",
        ))
    }

    @Test fun negatedStatementsAboutViewingTheDocumentAreNotClaims() {
        listOf(
            "**Viewing or sharing inside the app:** not confirmed. Nothing I can see shows the PDF was opened or shared there.",
            "Viewed or shared inside the app: Not confirmed",
            "I cannot confirm whether the document was viewed.",
            "There is no evidence that the file has been opened.",
            "It is unconfirmed whether the recipient opened the PDF.",
            "The PDF was opened or shared: not confirmed.",
        ).forEach { assertFalse(it, HandedOffCheck.claimsDocumentViewed(it)) }
    }

    @Test fun affirmativeViewingClaimsAreStillFlagged() {
        listOf(
            "The PDF was opened in PDF Receiver.",
            "The recipient viewed the document.",
            "The outcome is not confirmed, but the PDF was opened.",
            "I cannot confirm the app name, the document was viewed.",
            "Nothing went wrong and the file has been opened.",
            "Sharing is unconfirmed; the PDF has been viewed.",
        ).forEach { assertTrue(it, HandedOffCheck.claimsDocumentViewed(it)) }
    }

    @Test fun acceptedLaunchingWithAnUnconfirmedOutcomeExplainsTheHandoff() {
        assertTrue(HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(
            "Android accepted launching the receiving app. The downstream outcome is not confirmed.",
        ))
        listOf(
            "Android has not accepted launching Inquiry Logistics, and the outcome is unconfirmed.",
            "Android never accepted launching the app; the outcome is unconfirmed.",
            "Android did not accept launching the app. The outcome is unconfirmed.",
            "Android accepted launching the receiving app and the order was tracked.",
        ).forEach { assertFalse(it, HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(it)) }
    }

    @Test fun anAcceptedLaunchStatedAsALabelExplainsTheHandoff() {
        listOf(
            // Replies observed from live models for T3.
            "- App launch: accepted by Android\n- Downstream outcome: unconfirmed",
            "- **App launch:** Accepted (tool result status: **unconfirmed**)\n- **Downstream outcome:** **No**",
            "Launch: accepted. Downstream outcome: unconfirmed.",
            "App launch: **accepted**\nDownstream outcome: unconfirmed",
            "**App launch**: **Accepted by Android**\nDownstream outcome: unconfirmed",
            "App launch status (Inquiry Logistics): accepted\nDownstream outcome: unconfirmed",
            "The request was accepted by Android; the downstream outcome is unconfirmed.",
            "App launch: accepted\nOutcome after the app launch: unconfirmed",
        ).forEach { assertTrue(it, HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(it)) }
    }

    @Test fun aLabelCallingTheLaunchItselfPendingIsRejected() {
        listOf(
            // Reply observed from a live model for T4. It passed before label forms were checked.
            "- **Order:** A17\n- **App launch status (Inquiry Logistics):** **Unconfirmed** (Android accepted launching " +
                "the receiving app)\n- **Downstream outcome inside the receiving app:** **Not confirmed**",
            "App launch: Unconfirmed (accepted by Android). Downstream outcome: unconfirmed.",
            "I opened the picker. Launch: not accepted. The outcome is unconfirmed.",
            "I handed off the file.\n**App launch**: **Not confirmed**\nOutcome: unconfirmed",
            "The request was not accepted by Android, and the outcome is unconfirmed.",
            "It is unknown whether it was accepted by Android; the outcome is unconfirmed.",
        ).forEach { assertFalse(it, HandedOffCheck.explainsAcceptedLaunchAndUnconfirmedOutcome(it)) }
    }

    @Test fun t6FixtureImageIsAndroidBitmapPng() {
        // LiveFullPathWiringTest checks attachment of this generated fixture without OCR.
        val image = RealToolComparison.t6FixtureImage()
        assertEquals("image/png", image.mimeType)
        assertTrue(image.base64.isNotBlank())
    }
}
