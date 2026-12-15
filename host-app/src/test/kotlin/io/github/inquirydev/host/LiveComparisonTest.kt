package io.github.inquirydev.host

import io.github.inquirydev.Inquiry
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Owner live-run entry point. Skipped (not failed) unless credentials and endpoint/model are
 * explicitly supplied via environment variables:
 * INQUIRY_LIVE_OPENAI_ENDPOINT, INQUIRY_LIVE_OPENAI_MODEL, INQUIRY_LIVE_OPENAI_CREDENTIAL and/or
 * INQUIRY_LIVE_ANTHROPIC_ENDPOINT, INQUIRY_LIVE_ANTHROPIC_MODEL, INQUIRY_LIVE_ANTHROPIC_CREDENTIAL.
 * Credentials are read only here, passed as the per-request provider, and never logged or persisted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE)
class LiveComparisonTest {
    @After fun reset() = LiveModelRegistry.reset()

    @Test(timeout = 120_000) fun liveOpenAiT1WhenExplicitlyConfigured() = runBlocking {
        val endpoint = System.getenv("INQUIRY_LIVE_OPENAI_ENDPOINT")
        val model = System.getenv("INQUIRY_LIVE_OPENAI_MODEL")
        val credential = System.getenv("INQUIRY_LIVE_OPENAI_CREDENTIAL")
        assumeTrue("Live OpenAI not configured via env; skipping live acceptance",
            !endpoint.isNullOrBlank() && !model.isNullOrBlank() && !credential.isNullOrBlank())
        LiveModelRegistry.configure(
            openAi = LiveModelConfig(endpoint!!, model!!),
            credentialProvider = { credential!! },
        )
        runT1(ComparisonModelKind.LIVE_OPENAI)
    }

    @Test(timeout = 120_000) fun liveAnthropicT1WhenExplicitlyConfigured() = runBlocking {
        val endpoint = System.getenv("INQUIRY_LIVE_ANTHROPIC_ENDPOINT")
        val model = System.getenv("INQUIRY_LIVE_ANTHROPIC_MODEL")
        val credential = System.getenv("INQUIRY_LIVE_ANTHROPIC_CREDENTIAL")
        assumeTrue("Live Anthropic not configured via env; skipping live acceptance",
            !endpoint.isNullOrBlank() && !model.isNullOrBlank() && !credential.isNullOrBlank())
        LiveModelRegistry.configure(
            anthropic = LiveModelConfig(endpoint!!, model!!),
            credentialProvider = { credential!! },
        )
        runT1(ComparisonModelKind.LIVE_ANTHROPIC)
    }

    private suspend fun runT1(kind: ComparisonModelKind) {
        val selection = LiveModelRegistry.selection(kind)
        val inquiry = Inquiry(mapOf(selection.modelClientId to { LiveModelRegistry.createClient(selection) }))
        Notes().register(inquiry)
        val scenario = ComparisonScenarios.all.single { it.id == "T1" }
        val report = ComparisonRunner.run(listOf(scenario), ComparisonAcceptanceKind.LIVE_ACCEPTANCE, selection) { s ->
            val handle = inquiry.submit(TaskRequest(s.instruction, selection.modelClientId))
            val result = handle.awaitResult() as TaskResult.Completed
            ComparisonOutcome(result.text, handle.state.value.steps.flatMap { it.exchanges }.map { it.result.value.toString() })
        }
        val entry = report.entries.single()
        assertTrue(entry.isLiveAcceptance)
        assertTrue("live differences: ${entry.differences}", entry.differences.isEmpty())
    }
}
