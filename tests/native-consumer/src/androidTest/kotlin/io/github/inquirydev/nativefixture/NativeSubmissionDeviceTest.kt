package io.github.inquirydev.nativefixture

import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.nativebridge.NativeTasks
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class NativeSubmissionDeviceTest {
    @Test fun cSubmissionCompletesInThePublishedSdk() = runBlocking {
        val model = ToolModelClient { _, emit ->
            emit(ModelOutput.Text("Completed from C"))
            TokenUsage(0, 0)
        }
        val inquiry = Inquiry(mapOf("fixture" to { model }))
        val consumer = TaskConsumer()
        val session = consumer.open(NativeTasks(inquiry)).also { check(it != 0L) }
        try {
            val request = Json.encodeToString(TaskRequest("C submission", "fixture")).encodeToByteArray()
            // Command 0 uses the strict C wrapper in task_consumer.c.
            val operation = consumer.launch(session, 0, null, null, request, false).also { check(it != 0L) }
            try {
                withTimeout(10_000) {
                    while (consumer.releases(operation) == 0) delay(5)
                    assertEquals(1, consumer.releases(operation))
                    val reply = checkNotNull(consumer.take(operation)).decodeToString()
                    val taskId = Json.parseToJsonElement(reply).jsonObject.getValue("taskId").jsonPrimitive.content
                    val result = checkNotNull(inquiry.get(taskId)).awaitResult() as TaskResult.Completed
                    assertEquals("Completed from C", result.text)
                }
            } finally {
                consumer.dispose(operation)
            }
        } finally {
            consumer.close(session)
        }
    }
}
