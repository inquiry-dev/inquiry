package io.github.inquirydev.consumer

import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelClient
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TokenUsage

private val inquiry = Inquiry(mapOf("offline" to {
    ModelClient { instruction, emitText ->
        emitText("Received: ")
        emitText(instruction)
        TokenUsage(1, 2)
    }
}))

internal suspend fun runOfflineTask(instruction: String) =
    inquiry.submit(TaskRequest(instruction, "offline")).awaitResult()
