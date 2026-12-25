package io.github.inquirydev.consumer

import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelClient
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.TraceLevel
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MavenConsumerTest {
    @Test
    fun completesAnOfflineTaskThroughThePublishedSdk() = runBlocking {
        val result = withTimeout(5_000) { runOfflineTask("hello") }

        assertEquals(
            TaskResult.Completed("Received: hello", emptyList(), emptyList(), 1, TokenUsage(1, 2)),
            result,
        )
        val inquiry = Inquiry(mapOf("fixture" to {
            ModelClient { _, _ -> throw IllegalStateException("TRACE_EXCEPTION_CANARY") }
        }))
        val task = inquiry.submit(TaskRequest("TRACE_INPUT_CANARY", "fixture"))
        assertTrue(withTimeout(5_000) { task.awaitResult() } is TaskResult.Failed)
        val output = ByteArrayOutputStream()
        assertTrue(inquiry.traces.export(task.id, output))
        val exported = output.toString(Charsets.UTF_8.name())
        assertTrue(exported.contains(task.id))
        assertTrue(exported.contains("ModelClientFailure"))
        assertFalse(exported.contains("TRACE_INPUT_CANARY"))
        assertFalse(exported.contains("TRACE_EXCEPTION_CANARY"))
        assertTrue(runCatching {
            inquiry.traces.export(task.id, ByteArrayOutputStream(), TraceLevel.Full)
        }.exceptionOrNull() is IllegalStateException)
    }
}
