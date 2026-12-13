package io.github.inquirydev

import android.content.pm.ApplicationInfo
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class TraceReleaseExportTest {
    @Test fun releaseBuildRejectsCollectingAndExportingDetailsEvenWithDebuggableContext() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.flags = app.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        val inquiry = Inquiry(mapOf("local" to { ModelClient { _, _ -> TokenUsage(1, 1) } }), app.filesDir)
        val task = inquiry.submit(TaskRequest("CREDENTIAL_CANARY", "local"))
        task.awaitResult()
        for (level in listOf(TraceLevel.Verbose, TraceLevel.Full)) {
            assertTrue(runCatching {
                inquiry.traces.configureDetails(app, level, TraceDetailReview { _, candidate -> candidate })
            }.exceptionOrNull() is IllegalStateException)
            val output = ByteArrayOutputStream()
            assertTrue(runCatching { inquiry.traces.export(task.id, output, level) }.exceptionOrNull() is IllegalStateException)
            assertEquals(0, output.size())
        }
        val standard = ByteArrayOutputStream()
        assertTrue(inquiry.traces.export(task.id, standard))
        val document = Json.parseToJsonElement(standard.toByteArray().decodeToString()).jsonObject
        assertEquals(JsonPrimitive("standard"), document["level"])
        assertTrue(document.keys.none { it == "details" || it == "screenshots" })
    }
}
