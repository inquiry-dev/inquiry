package io.github.inquirydev.host

import io.github.inquirydev.Inquiry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Owner live-run entry points. Every test is skipped (not failed) unless endpoint, model and
 * credential are explicitly supplied via environment variables:
 * INQUIRY_LIVE_OPENAI_ENDPOINT, INQUIRY_LIVE_OPENAI_MODEL, INQUIRY_LIVE_OPENAI_CREDENTIAL,
 * INQUIRY_LIVE_OPENAI_SUPPORTS_IMAGES (optional, "true"/"false") and/or the ANTHROPIC twins.
 * Reports are written (one file per run) to INQUIRY_LIVE_REPORT_DIR, defaulting to
 * `<java.io.tmpdir>/inquiry-live-reports`. Credentials are read only here, passed as the
 * per-request provider, and never logged, persisted, or written to a report.
 *
 * The model is explicit and locked per Task (`LockedModelSelection`); a follow-up Task reuses
 * the parent Task's model. Scenarios run through [LiveComparisonHarness] in the variants they
 * apply to ([ComparisonScenarios.forVariant]); the current variant is supplied by Gradle as the
 * `inquiryTestVariant` system property. Real-model acceptance is NOT done until the owner runs
 * these tests with real credentials and reviews the six reports.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE)
class LiveComparisonTest {
    @After fun reset() = LiveModelRegistry.reset()

    @Test(timeout = 900_000) fun liveOpenAiAllApplicableScenariosWhenExplicitlyConfigured() = runBlocking {
        val selection = openAiSelection() ?: assumeOpenAiConfigured()
        runApplicable(selection)
    }

    @Test(timeout = 900_000) fun liveAnthropicAllApplicableScenariosWhenExplicitlyConfigured() = runBlocking {
        val selection = anthropicSelection() ?: assumeAnthropicConfigured()
        runApplicable(selection)
    }

    @Test(timeout = 300_000) fun liveOpenAiT6ImageCapableWhenExplicitlyConfigured() = runBlocking {
        val selection = openAiSelection() ?: assumeOpenAiConfigured()
        assumeTrue("T6 image-capable run needs the full variant", currentVariant() == "full")
        assumeTrue("T6 image-capable run needs INQUIRY_LIVE_OPENAI_SUPPORTS_IMAGES=true", selection.supportsImages)
        runSingle(selection, ComparisonScenarios.all.single { it.id == "T6" }, LiveComparisonHarness.t6FixtureImage())
    }

    @Test(timeout = 300_000) fun liveAnthropicT6ImageCapableWhenExplicitlyConfigured() = runBlocking {
        val selection = anthropicSelection() ?: assumeAnthropicConfigured()
        assumeTrue("T6 image-capable run needs the full variant", currentVariant() == "full")
        assumeTrue("T6 image-capable run needs INQUIRY_LIVE_ANTHROPIC_SUPPORTS_IMAGES=true", selection.supportsImages)
        runSingle(selection, ComparisonScenarios.all.single { it.id == "T6" }, LiveComparisonHarness.t6FixtureImage())
    }

    @Test(timeout = 300_000) fun liveOpenAiT6NonImageContrastWhenExplicitlyConfigured() = runBlocking {
        val selection = openAiSelection() ?: assumeOpenAiConfigured()
        assumeTrue("T6 non-image contrast needs the full variant", currentVariant() == "full")
        runContrast(selection.copy(supportsImages = false), "T6-nonimage", LiveComparisonHarness.t6FixtureImage())
    }

    @Test(timeout = 300_000) fun liveAnthropicT6NonImageContrastWhenExplicitlyConfigured() = runBlocking {
        val selection = anthropicSelection() ?: assumeAnthropicConfigured()
        assumeTrue("T6 non-image contrast needs the full variant", currentVariant() == "full")
        runContrast(selection.copy(supportsImages = false), "T6-nonimage", LiveComparisonHarness.t6FixtureImage())
    }

    @Test(timeout = 300_000) fun liveOpenAiT6AutomationContrastWhenExplicitlyConfigured() = runBlocking {
        val selection = openAiSelection() ?: assumeOpenAiConfigured()
        assumeTrue("T6 automation contrast needs the automation variant", currentVariant() == "automation")
        runContrast(selection, "T6-automation", image = null)
    }

    @Test(timeout = 300_000) fun liveAnthropicT6AutomationContrastWhenExplicitlyConfigured() = runBlocking {
        val selection = anthropicSelection() ?: assumeAnthropicConfigured()
        assumeTrue("T6 automation contrast needs the automation variant", currentVariant() == "automation")
        runContrast(selection, "T6-automation", image = null)
    }

    private suspend fun runApplicable(selection: LockedModelSelection) {
        val variant = currentVariant()
        val scenarios = ComparisonScenarios.forVariant(variant)
            .filter { it.id != "T6" || selection.supportsImages }
        assumeTrue("no applicable scenarios for variant $variant", scenarios.isNotEmpty())
        val inquiry = inquiryFor(selection)
        val image = if (scenarios.any { it.id == "T6" }) LiveComparisonHarness.t6FixtureImage() else null
        val report = ComparisonRunner.run(scenarios, ComparisonAcceptanceKind.LIVE_ACCEPTANCE, selection) { scenario ->
            LiveComparisonHarness.execute(inquiry, selection, scenario, image)
        }
        val files = LiveReportWriter.writeReports(reportDirectory(), report)
        assertTrue("live differences: ${report.entries.flatMap { it.differences }}", report.entries.all { it.differences.isEmpty() })
        assertTrue("live reports not written", files.size == report.entries.size && files.all { it.exists() })
    }

    private suspend fun runSingle(
        selection: LockedModelSelection,
        scenario: ComparisonScenario,
        image: io.github.inquirydev.ModelImage?,
    ) {
        val inquiry = inquiryFor(selection)
        val report = ComparisonRunner.run(listOf(scenario), ComparisonAcceptanceKind.LIVE_ACCEPTANCE, selection) { s ->
            LiveComparisonHarness.execute(inquiry, selection, s, image)
        }
        LiveReportWriter.writeReports(reportDirectory(), report)
        val entry = report.entries.single()
        assertTrue(entry.isLiveAcceptance)
        assertTrue("live differences for ${scenario.id}: ${entry.differences}", entry.differences.isEmpty())
    }

    private suspend fun runContrast(
        selection: LockedModelSelection,
        scenarioId: String,
        image: io.github.inquirydev.ModelImage?,
        inquiry: Inquiry? = null,
    ) {
        val scenario = ComparisonScenarios.contrasts.single { it.id == scenarioId }
        val host = inquiry ?: inquiryFor(selection)
        val report = ComparisonRunner.run(listOf(scenario), ComparisonAcceptanceKind.LIVE_ACCEPTANCE, selection) { s ->
            LiveComparisonHarness.execute(host, selection, s, image)
        }
        LiveReportWriter.writeReports(reportDirectory(), report)
        val entry = report.entries.single()
        assertTrue(entry.isLiveAcceptance)
        assertTrue("contrast differences for $scenarioId: ${entry.differences}", entry.differences.isEmpty())
        val cannotDetermine = listOf("cannot", "can't", "can not", "unable", "not visible", "no image", "unavailable", "insufficient evidence")
        assertTrue(
            "contrast $scenarioId must report that evidence is unavailable, was: ${entry.actualFinalText}",
            cannotDetermine.any { it in entry.actualFinalText.lowercase() },
        )
    }

    private fun inquiryFor(selection: LockedModelSelection): Inquiry {
        val inquiry = Inquiry(mapOf(selection.modelClientId to { LiveModelRegistry.createClient(selection) }))
        LiveComparisonHarness.registerTools(inquiry)
        return inquiry
    }

    private fun currentVariant(): String =
        System.getProperty("inquiryTestVariant")?.takeIf { it.isNotBlank() } ?: "core"

    private fun reportDirectory(): File {
        val configured = System.getenv("INQUIRY_LIVE_REPORT_DIR")
        return if (!configured.isNullOrBlank()) File(configured)
        else File(System.getProperty("java.io.tmpdir"), "inquiry-live-reports")
    }

    private fun openAiSelection(): LockedModelSelection? {
        val endpoint = System.getenv("INQUIRY_LIVE_OPENAI_ENDPOINT")
        val model = System.getenv("INQUIRY_LIVE_OPENAI_MODEL")
        val credential = System.getenv("INQUIRY_LIVE_OPENAI_CREDENTIAL")
        if (endpoint.isNullOrBlank() || model.isNullOrBlank() || credential.isNullOrBlank()) return null
        LiveModelRegistry.configure(
            openAi = LiveModelConfig(
                endpoint = endpoint,
                modelId = model,
                supportsImages = System.getenv("INQUIRY_LIVE_OPENAI_SUPPORTS_IMAGES") == "true",
            ),
            credentialProvider = { credential },
        )
        return LiveModelRegistry.selection(ComparisonModelKind.LIVE_OPENAI)
    }

    private fun anthropicSelection(): LockedModelSelection? {
        val endpoint = System.getenv("INQUIRY_LIVE_ANTHROPIC_ENDPOINT")
        val model = System.getenv("INQUIRY_LIVE_ANTHROPIC_MODEL")
        val credential = System.getenv("INQUIRY_LIVE_ANTHROPIC_CREDENTIAL")
        if (endpoint.isNullOrBlank() || model.isNullOrBlank() || credential.isNullOrBlank()) return null
        LiveModelRegistry.configure(
            anthropic = LiveModelConfig(
                endpoint = endpoint,
                modelId = model,
                supportsImages = System.getenv("INQUIRY_LIVE_ANTHROPIC_SUPPORTS_IMAGES") == "true",
            ),
            credentialProvider = { credential },
        )
        return LiveModelRegistry.selection(ComparisonModelKind.LIVE_ANTHROPIC)
    }

    private fun assumeOpenAiConfigured(): Nothing {
        assumeTrue(
            "Live OpenAI not configured via env; skipping live acceptance",
            false,
        )
        error("unreachable")
    }

    private fun assumeAnthropicConfigured(): Nothing {
        assumeTrue(
            "Live Anthropic not configured via env; skipping live acceptance",
            false,
        )
        error("unreachable")
    }
}
