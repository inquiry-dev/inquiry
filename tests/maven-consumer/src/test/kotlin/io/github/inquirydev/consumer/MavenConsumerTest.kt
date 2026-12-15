package io.github.inquirydev.consumer

import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class MavenConsumerTest {
    @Test
    fun completesAnOfflineTaskThroughThePublishedSdk() = runBlocking {
        val result = withTimeout(5_000) { runOfflineTask("hello") }

        assertEquals(
            TaskResult.Completed("Received: hello", emptyList(), emptyList(), 1, TokenUsage(1, 2)),
            result,
        )
    }
}
