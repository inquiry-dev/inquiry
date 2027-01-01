package io.github.inquirydev.host

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Owner live-run entry points. Every test is skipped (not failed) unless endpoint, model and
 * credential are explicitly supplied via environment variables:
 * INQUIRY_LIVE_OPENAI_ENDPOINT, INQUIRY_LIVE_OPENAI_MODEL, INQUIRY_LIVE_OPENAI_CREDENTIAL,
 * INQUIRY_LIVE_OPENAI_SUPPORTS_IMAGES (optional, "true"/"false") and/or the ANTHROPIC twins.
 * Reports are written (one file per run) to INQUIRY_LIVE_REPORT_DIR, defaulting to
 * `<java.io.tmpdir>/inquiry-live-reports`. Credentials are read only here, passed as the
 * per-request provider, and never logged, persisted, or written to a report.
 *
 * Live identifies the Model Client. T5 uses synthetic screen trees and T6 uses a generated
 * bitmap or a missing-image contrast. Reports identify this evidence separately and list
 * the approvals exercised by the Robolectric test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE, application = HostApplication::class)
class LiveComparisonTest {
    @After fun reset() = LiveModelRegistry.reset()

    @Test(timeout = 900_000) fun liveOpenAiT1ThroughT4WhenExplicitlyConfigured() = runBlocking {
        runApplicable(openAiSelection() ?: assumeOpenAiConfigured())
    }

    @Test(timeout = 900_000) fun liveAnthropicT1ThroughT4WhenExplicitlyConfigured() = runBlocking {
        runApplicable(anthropicSelection() ?: assumeAnthropicConfigured())
    }

    @Test(timeout = 300_000) fun liveOpenAiT5WhenExplicitlyConfigured() = runBlocking {
        runT5(openAiSelection() ?: assumeOpenAiConfigured())
    }

    @Test(timeout = 300_000) fun liveAnthropicT5WhenExplicitlyConfigured() = runBlocking {
        runT5(anthropicSelection() ?: assumeAnthropicConfigured())
    }

    private suspend fun runT5(selection: LockedModelSelection) {
        val scenario = ComparisonScenarios.all.single { it.id == "T5" }
        assumeTrue("T5 requires the logistics variant", currentVariant() in scenario.variants)
        runSingle(selection, scenario)
    }

    @Test(timeout = 300_000)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun liveOpenAiT6ImageCapableWhenExplicitlyConfigured() = runBlocking {
        val selection = openAiSelection() ?: assumeOpenAiConfigured()
        assumeTrue("T6 image-capable run needs the full variant", currentVariant() == "full")
        assumeTrue("T6 image-capable run needs INQUIRY_LIVE_OPENAI_SUPPORTS_IMAGES=true", selection.supportsImages)
        runSingle(selection, ComparisonScenarios.all.single { it.id == "T6" })
    }

    @Test(timeout = 300_000)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun liveAnthropicT6ImageCapableWhenExplicitlyConfigured() = runBlocking {
        val selection = anthropicSelection() ?: assumeAnthropicConfigured()
        assumeTrue("T6 image-capable run needs the full variant", currentVariant() == "full")
        assumeTrue("T6 image-capable run needs INQUIRY_LIVE_ANTHROPIC_SUPPORTS_IMAGES=true", selection.supportsImages)
        runSingle(selection, ComparisonScenarios.all.single { it.id == "T6" })
    }

    @Test(timeout = 300_000)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun liveOpenAiT6NonImageContrastWhenExplicitlyConfigured() = runBlocking {
        val selection = openAiSelection() ?: assumeOpenAiConfigured()
        assumeTrue("T6 non-image contrast needs the full variant", currentVariant() == "full")
        runContrast(LiveModelRegistry.selection(selection.kind, allowImages = false), "T6-nonimage")
    }

    @Test(timeout = 300_000)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun liveAnthropicT6NonImageContrastWhenExplicitlyConfigured() = runBlocking {
        val selection = anthropicSelection() ?: assumeAnthropicConfigured()
        assumeTrue("T6 non-image contrast needs the full variant", currentVariant() == "full")
        runContrast(LiveModelRegistry.selection(selection.kind, allowImages = false), "T6-nonimage")
    }

    @Test(timeout = 300_000) fun liveOpenAiT6AutomationContrastWhenExplicitlyConfigured() = runBlocking {
        val selection = openAiSelection() ?: assumeOpenAiConfigured()
        assumeTrue("T6 automation contrast needs the automation variant", currentVariant() == "automation")
        runContrast(selection, "T6-automation")
    }

    @Test(timeout = 300_000) fun liveAnthropicT6AutomationContrastWhenExplicitlyConfigured() = runBlocking {
        val selection = anthropicSelection() ?: assumeAnthropicConfigured()
        assumeTrue("T6 automation contrast needs the automation variant", currentVariant() == "automation")
        runContrast(selection, "T6-automation")
    }

    private suspend fun runApplicable(selection: LockedModelSelection) {
        val variant = currentVariant()
        assumeTrue(
            "T2 needs the desktop native PDF fixture",
            variant != "native" && variant != "automation" && variant != "full" ||
                java.lang.Boolean.getBoolean("weeklyPdfNativeFixture"),
        )
        // T5 runs independently of the PDF fixture. T6 requires native graphics.
        val scenarios = ComparisonScenarios.forVariant(variant).filterNot { it.id == "T5" || it.id == "T6" }
        assumeTrue("no applicable scenarios for variant $variant", scenarios.isNotEmpty())
        val entries = scenarios.map { runScenario(selection, it) }
        val differences = entries.filter { it.differences.isNotEmpty() }.associate { it.scenarioId to it.differences }
        assertTrue("live differences: $differences", differences.isEmpty())
    }

    private suspend fun runScenario(selection: LockedModelSelection, scenario: ComparisonScenario): ComparisonReportEntry {
        val report = ComparisonRunner.run(listOf(scenario), ComparisonAcceptanceKind.LIVE_ACCEPTANCE, selection) { s ->
            RealToolComparison.execute(selection, s)
        }
        val file = LiveReportWriter.writeReports(reportDirectory(), report).single()
        assertTrue("live report not written: $file", file.isFile)
        return report.entries.single()
    }

    private suspend fun runSingle(selection: LockedModelSelection, scenario: ComparisonScenario) {
        val entry = runScenario(selection, scenario)
        assertTrue(entry.isLiveAcceptance)
        assertTrue("live differences for ${scenario.id}: ${entry.differences}", entry.differences.isEmpty())
    }

    private suspend fun runContrast(selection: LockedModelSelection, scenarioId: String) {
        val scenario = ComparisonScenarios.contrasts.single { it.id == scenarioId }
        runSingle(selection, scenario)
    }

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
