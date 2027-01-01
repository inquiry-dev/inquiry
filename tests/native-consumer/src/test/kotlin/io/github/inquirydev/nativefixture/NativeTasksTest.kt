package io.github.inquirydev.nativefixture

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.Signature
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import io.github.inquirydev.FileReadResult
import io.github.inquirydev.HostUiKind
import io.github.inquirydev.HostUiRequest
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.NetworkModelClient
import io.github.inquirydev.TaskEvent
import io.github.inquirydev.TaskLimits
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.nativebridge.NativeHostTools
import io.github.inquirydev.nativebridge.NativeTasks
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowStatFs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE)
class NativeTasksTest {
    @Test
    fun nativeSubmitAndFollowUpPreserveExternalData() = runBlocking {
        val seen = mutableListOf<ModelRequest>()
        val inquiry = Inquiry(mapOf("fixture" to { ToolModelClient { input, _ ->
            seen += input
            TokenUsage(1, 0)
        } }))
        Session(TaskConsumer(), NativeTasks(inquiry)).use { session ->
            val root = session.reply(Command.Submit,
                input = """{"instruction":"Read","modelClientId":"fixture","externalData":"first"}""").text("taskId")
            checkNotNull(inquiry.get(root)).awaitResult()
            val follow = session.reply(Command.FollowUp, root,
                input = """{"instruction":"Compare","modelClientId":"fixture","externalData":"second"}""").text("taskId")
            checkNotNull(inquiry.get(follow)).awaitResult()
            assertEquals("Read", seen.first().instruction)
            assertEquals("first", seen.last().conversation.single().externalData)
            assertEquals("second", seen.last().externalData)
        }
    }

    @Test
    fun nativeObservationTracksNetworkPauseAndManualResumeWithoutReplayingTools() = runBlocking {
        val online = MutableStateFlow(true)
        val effect = AtomicInteger()
        val runTool = CompletableDeferred<Unit>()
        val remote = object : ToolModelClient, NetworkModelClient {
            override suspend fun generate(
                request: ModelRequest,
                emit: suspend (ModelOutput) -> Unit,
            ): TokenUsage {
                if (request.history.isEmpty()) {
                    runTool.await()
                    emit(ModelOutput.Call(ToolCall("effect", "save", "{}")))
                } else {
                    assertEquals("effect", request.history.single().call.id)
                    emit(ModelOutput.Text("Done"))
                }
                return TokenUsage(0, 0)
            }
        }
        val inquiry = Inquiry(mapOf("fixture" to { remote }), connectivity = online)
        inquiry.tools.register("save", "Save an effect", "{}") {
            effect.incrementAndGet()
            online.value = false
            null
        }
        val request = Json.encodeToString(TaskRequest("save", "fixture", limits = TaskLimits(networkWaitTimeoutMillis = 1_000)))
        Session(TaskConsumer(), NativeTasks(inquiry)).use { native ->
            val id = native.reply(Command.Submit, input = request).text("taskId")
            native.start(Command.Observe, id).use { live ->
                assertMessage(live.next(), "snapshot", id)
                runTool.complete(Unit)
                val wait = live.until("networkWaiting")
                assertMessage(wait, "networkWaiting", id)
                assertEquals("1000", wait.getValue("wait").jsonObject.text("timeoutMillis"))
                val pause = live.until("paused")
                assertMessage(pause, "paused", id)
                assertEquals("NetworkTimeout", pause.text("reason"))

                native.start(Command.Observe, id).use { reattached ->
                    val snapshot = reattached.next()
                    assertMessage(snapshot, "snapshot", id)
                    assertEquals("NetworkTimeout", snapshot.text("pauseReason"))
                    online.value = true
                    val reply = native.reply(Command.Record, id)
                    assertMessage(reply, "record", id)
                    val record = reply.getValue("record").jsonObject
                    assertTrue(record["networkCheckpoint"] is JsonObject)
                    assertEquals(JsonNull, record["result"])
                    assertNull(inquiry.get(id)?.state?.value?.result)
                    assertEquals(1, effect.get())

                    assertEquals(id, inquiry.resume(id)?.id)
                    assertMessage(live.until("resumed"), "resumed", id)
                    assertMessage(reattached.until("resumed"), "resumed", id)
                    assertMessage(live.until("finished"), "finished", id)
                    assertEquals("Done", native.reply(Command.Result, id).getValue("result").jsonObject.text("text"))
                    assertEquals(1, effect.get())
                }
            }
        }
    }

    @Test
    fun nativeTaskCancellationRollsBackAFileImportedByItsNativeTool() = runBlocking {
        val model = ToolModelClient { _, emit ->
            emit(ModelOutput.Call(ToolCall("file", "native_import", "{}")))
            TokenUsage(0, 0)
        }
        val inquiry = Inquiry(mapOf("fixture" to { model }))
        val consumer = TaskConsumer()
        val source = File.createTempFile("inquiry-import-", ".txt")
        try {
            source.writeText("native data")
            assertTrue(consumer.registerImport(NativeHostTools(inquiry.tools), source.path.encodeToByteArray()))
            Session(consumer, NativeTasks(inquiry)).use { native ->
                val id = native.reply(Command.Submit, input = request("import")).text("taskId")
                native.start(Command.Observe, id).use { observation ->
                    assertMessage(observation.next(), "snapshot", id)
                    val fileId = withTimeout(8_000) {
                        var imported = consumer.importedFile()
                        while (imported == null) {
                            delay(10)
                            imported = consumer.importedFile()
                        }
                        imported
                    }
                    val task = checkNotNull(inquiry.get(id))
                    val files = inquiry.conversations.files(task.conversationId)
                    val imported = files.openRead(fileId) as FileReadResult.Opened
                    assertEquals("native data", imported.stream.bufferedReader().use { it.readText() })
                    assertEquals("native data", source.readText())

                    assertMessage(native.reply(Command.Cancel, id), "cancelled", id)
                    val finished = observation.until("finished")
                    assertMessage(finished, "finished", id)
                    assertEquals("cancelled", finished.getValue("result").jsonObject.text("type"))
                    observation.released()
                    assertEquals(TaskResult.Cancelled, task.awaitResult())
                    assertEquals(FileReadResult.Unavailable, files.openRead(fileId))
                    assertFalse(consumer.finishImport())
                }
            }
        } finally {
            source.delete()
        }
    }

    @Test
    fun nativeAndKotlinSeeTheSameTaskAndRequests() = runBlocking {
        val start = CompletableDeferred<Unit>()
        val questionGate = CompletableDeferred<Unit>()
        val model = ToolModelClient { request, emit ->
            if (request.instruction == "next") {
                emit(ModelOutput.Text("Follow-up"))
            } else {
                when (request.history.size) {
                    0 -> {
                        start.await()
                        emit(ModelOutput.Text("第一段🙂"))
                        questionGate.await()
                        emit(ModelOutput.Call(ToolCall("question-call", "ask_user", """{"prompt":"Which one?"}""")))
                    }
                    1 -> emit(ModelOutput.Call(ToolCall("count-call", "native_count", "{}")))
                    else -> emit(ModelOutput.Text("Finished ✓"))
                }
            }
            TokenUsage(2, 3)
        }
        val inquiry = Inquiry(mapOf("fixture" to { model }))
        val adapter = NativeTasks(inquiry)
        val consumer = TaskConsumer()
        val initialCount = consumer.toolCalls()
        assertTrue(consumer.registerTool(NativeHostTools(inquiry.tools)))
        Session(consumer, adapter).use { native ->
            val id = native.reply(Command.Submit, input = request("root")).text("taskId")
            val task = checkNotNull(inquiry.get(id))
            val kotlinSnapshot = CompletableDeferred<Unit>()
            val kotlinView = async {
                withTimeout(8_000) {
                    task.observe().onEach { if (it is TaskEvent.Snapshot) kotlinSnapshot.complete(Unit) }.toList()
                }
            }
            withTimeout(8_000) { kotlinSnapshot.await() }

            native.start(Command.Observe, id).use { first ->
                assertMessage(first.next(), "snapshot", id)
                start.complete(Unit)
                assertEquals("第一段🙂", first.until("textDelta").text("text"))
                assertTrue(first.stop())
                first.released()
                assertFalse(first.stop())
                assertNull(task.state.value.result)
                assertNull(first.take())
            }

            native.start(Command.Observe, id).use { second ->
                assertEquals("第一段🙂", second.next().text("text"))
                questionGate.complete(Unit)
                val questionEvent = second.until("questionAsked")
                val question = questionEvent.getValue("question").jsonObject
                val questionId = question.text("id")
                assertEquals(task.state.value.pendingQuestion?.id, questionId)
                assertEquals("question-call", questionEvent.text("toolCallId"))
                assertMessage(native.reply(Command.Answer, id, questionId, "第二個🙂"), "applied", id)
                assertMessage(native.reply(Command.Answer, id, questionId, "late"), "noLongerPending", id)
                val answer = second.until("questionAnswered").getValue("answer").jsonObject
                assertEquals("第二個🙂", answer.text("text"))

                assertEquals("question-call", second.until("toolResult").text("toolCallId"))
                assertEquals("count-call", second.until("toolCall").text("toolCallId"))
                val approvalEvent = second.until("approvalRequested")
                val approval = approvalEvent.getValue("request").jsonObject
                val approvalId = approval.text("id")
                assertEquals(task.state.value.pendingApproval?.id, approvalId)
                assertEquals("count-call", approvalEvent.text("toolCallId"))
                assertMessage(native.reply(Command.Approval, id, approvalId, allow("Always")), "invalidRequest", id)
                assertMessage(native.reply(Command.Approval, id, "unknown", allow("Once")), "noLongerPending", id)
                assertMessage(native.reply(Command.Approval, id, approvalId, allow("Once")), "applied", id)
                assertMessage(native.reply(Command.Approval, id, approvalId, allow("Once")), "noLongerPending", id)
                assertEquals(approvalId, second.until("approvalResolved").text("requestId"))
                assertEquals("count-call", second.until("toolResult").text("toolCallId"))
                val terminal = second.until("finished")
                second.released()

                val kotlinEvents = kotlinView.await()
                assertEquals("第一段🙂", kotlinEvents.filterIsInstance<TaskEvent.TextDelta>().first().text)
                assertEquals(questionId, kotlinEvents.filterIsInstance<TaskEvent.QuestionAsked>().single().question.id)
                assertEquals(approvalId, kotlinEvents.filterIsInstance<TaskEvent.ApprovalRequested>().single().request.id)
                assertEquals(1, kotlinEvents.filterIsInstance<TaskEvent.Tool.Result>().count { it.toolCallId == "count-call" })
                val kotlinResult = kotlinEvents.filterIsInstance<TaskEvent.Finished>().single().result
                assertEquals(Json.encodeToJsonElement(kotlinResult), terminal.getValue("result"))
                assertEquals(initialCount + 1, consumer.toolCalls())
                val record = native.reply(Command.Record, id)
                assertMessage(record, "record", id)
                assertEquals(Json { encodeDefaults = true }.encodeToJsonElement(inquiry.record(id)), record.getValue("record"))
                val result = native.reply(Command.Result, id)
                assertMessage(result, "result", id)
                assertEquals(terminal.getValue("result"), result.getValue("result"))
            }

            native.start(Command.Observe, id).use { saved ->
                assertMessage(saved.next(), "snapshot", id)
                assertMessage(saved.next(), "finished", id)
                saved.released()
                assertNull(saved.take())
            }
            val next = native.reply(Command.FollowUp, id, input = request("next"))
            assertEquals("started", next.text("kind"))
            assertEquals(task.conversationId, next.text("conversationId"))
            val nextId = next.text("taskId")
            assertNotEquals(id, nextId)
            assertEquals(id, checkNotNull(inquiry.get(nextId)).previousTaskId)
            val stale = native.reply(Command.FollowUp, id, input = request("stale"))
            assertMessage(stale, "notLatest", id)
            assertEquals(nextId, stale.text("latestTaskId"))
            assertEquals("Follow-up", native.reply(Command.Result, nextId).getValue("result").jsonObject.text("text"))
        }
    }

    @Test
    fun observerReleaseIsIndependentOfTaskCancellation() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val model = ToolModelClient { _, emit ->
            gate.await()
            emit(ModelOutput.Text("Continued"))
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("fixture" to { model }))
        val adapter = NativeTasks(inquiry)
        val consumer = TaskConsumer()
        Session(consumer, adapter).use { native ->
            val id = native.reply(Command.Submit, input = request("working")).text("taskId")
            val live = checkNotNull(inquiry.get(id))
            native.start(Command.Observe, id, stopInCallback = true).use { selfStopping ->
                assertMessage(selfStopping.next(), "snapshot", id)
                selfStopping.released()
                assertTrue(consumer.stoppedInCallback(selfStopping.handle))
                assertNull(live.state.value.result)
                assertNull(selfStopping.take())
            }
            Session(consumer, adapter).use { other ->
                other.start(Command.Observe, id).use { closed ->
                    assertMessage(closed.next(), "snapshot", id)
                    other.close()
                    closed.released()
                    assertFalse(closed.stop())
                    assertEquals(0L, consumer.launch(other.id, Command.Record.ordinal, id.encodeToByteArray(), null, null, false))
                    assertNull(live.state.value.result)
                    assertNull(closed.take())
                }
            }
            native.start(Command.Result, id).use { result ->
                native.start(Command.Observe, id).use { observation ->
                    assertMessage(observation.next(), "snapshot", id)
                    assertMessage(native.reply(Command.FollowUp, id, input = request("early")), "unfinished", id)
                    assertMessage(native.reply(Command.Cancel, id), "cancelled", id)
                    assertEquals(TaskResult.Cancelled, withTimeout(8_000) { live.awaitResult() })
                    assertEquals("cancelled", observation.until("finished").getValue("result").jsonObject.text("type"))
                    observation.released()
                }
                assertEquals("cancelled", result.next().getValue("result").jsonObject.text("type"))
                result.released()
            }
            assertMessage(native.reply(Command.Cancel, id), "notCancelled", id)
            assertMessage(native.reply(Command.Record, "missing"), "notFound", "missing")
            assertEquals("invalidRequest", native.reply(Command.Submit, input = "{").text("kind"))
        }
    }

    @Test
    fun callbacksRetainRequestIdsAfterQuestionAndApprovalDeadlines() {
        val questionGate = CompletableDeferred<Unit>()
        val approvalGate = CompletableDeferred<Unit>()
        val model = ToolModelClient { request, emit ->
            when (request.instruction) {
                "question" -> {
                    questionGate.await()
                    emit(ModelOutput.Call(ToolCall("expires", "ask_user", """{"prompt":"Still there?"}""")))
                }
                "approval" -> if (request.history.isEmpty()) {
                    approvalGate.await()
                    emit(ModelOutput.Call(ToolCall("expires", "native_count", "{}")))
                } else {
                    emit(ModelOutput.Text("Approval expired"))
                }
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("fixture" to { model }))
        val adapter = NativeTasks(inquiry)
        val consumer = TaskConsumer()
        assertTrue(consumer.registerTool(NativeHostTools(inquiry.tools)))
        val initialCount = consumer.toolCalls()
        Session(consumer, adapter).use { native ->
            val questionRequest = """{"instruction":"question","modelClientId":"fixture","questionTimeoutMillis":100}"""
            val questionTask = native.reply(Command.Submit, input = questionRequest).text("taskId")
            native.start(Command.Observe, questionTask).use { observation ->
                assertMessage(observation.next(), "snapshot", questionTask)
                questionGate.complete(Unit)
                val questionId = observation.until("questionAsked").getValue("question").jsonObject.text("id")
                val result = observation.until("finished").getValue("result").jsonObject
                assertEquals("QuestionExpired", result.text("reason"))
                observation.released()
                assertMessage(native.reply(Command.Answer, questionTask, questionId, "late"), "noLongerPending", questionTask)
            }

            val approvalRequest = """{"instruction":"approval","modelClientId":"fixture","approvalTimeoutMillis":100}"""
            val approvalTask = native.reply(Command.Submit, input = approvalRequest).text("taskId")
            native.start(Command.Observe, approvalTask).use { observation ->
                assertMessage(observation.next(), "snapshot", approvalTask)
                approvalGate.complete(Unit)
                val approvalId = observation.until("approvalRequested").getValue("request").jsonObject.text("id")
                val resolved = observation.until("approvalResolved")
                assertEquals(approvalId, resolved.text("requestId"))
                assertEquals("reject", resolved.getValue("decision").jsonObject.text("kind"))
                assertMessage(native.reply(Command.Approval, approvalTask, approvalId, allow("Once")), "noLongerPending", approvalTask)
                assertMessage(observation.until("finished"), "finished", approvalTask)
                observation.released()
                assertEquals(initialCount, consumer.toolCalls())
            }
        }
    }

    @Test
    fun nativeObserversCanSeeSdkHandoffWaitsButCannotApproveThem() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val target = ComponentName("test.inquiry.recipient", "test.inquiry.recipient.Receive")
        val manager = shadowOf(app.packageManager)
        val application = ApplicationInfo().apply {
            packageName = target.packageName
            uid = 12345
            enabled = true
        }
        manager.installPackage(PackageInfo().apply {
            packageName = target.packageName
            applicationInfo = application
            signatures = arrayOf(Signature(byteArrayOf(1)))
        })
        manager.addOrUpdateActivity(ActivityInfo().apply {
            packageName = target.packageName
            name = target.className
            applicationInfo = application
            exported = true
            enabled = true
        })
        for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_GET_CONTENT)) {
            manager.addIntentFilterForActivity(target, IntentFilter(action).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                if (action == Intent.ACTION_GET_CONTENT) addCategory(Intent.CATEGORY_OPENABLE)
                addDataType("text/plain")
            })
        }
        manager.addIntentFilterForActivity(target, IntentFilter(Intent.ACTION_SEND).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addDataType("application/pdf")
        })
        ShadowStatFs.registerStats(app.noBackupFilesDir.resolve("inquiry-shares"), 100, 99, 99)

        val inquiry = Inquiry(app, mapOf("fixture" to {
            ToolModelClient { request, emit ->
                if (request.history.isEmpty()) {
                    val action = request.instruction
                    val args = when (action) {
                        "share_text" -> """{"text":"Synthetic draft"}"""
                        "pick_content" -> """{"mimeType":"text/plain"}"""
                        else -> "{}"
                    }
                    val call = if (action == "share_file") ToolCall("prepare", "register_fixture_pdf", "{}")
                    else ToolCall("handoff", action, args)
                    emit(ModelOutput.Call(call))
                } else if (request.history.last().call.name == "register_fixture_pdf") {
                    val fileId = checkNotNull(request.history.last().result.value).jsonPrimitive.content
                    val args = buildJsonObject { put("fileId", fileId) }
                    emit(ModelOutput.Call(ToolCall("handoff", "share_file", args.toString())))
                } else {
                    emit(ModelOutput.Text("Continued"))
                }
                TokenUsage(1, 1)
            }
        }))
        inquiry.tools.register("register_fixture_pdf", "Register the synthetic PDF", """{"type":"object"}""") {
            val file = app.cacheDir.resolve("native-approval-fixture.pdf").apply { writeText("%PDF-1.4\n%%EOF\n") }
            JsonPrimitive(inquiry.tools.files().register(file, "application/pdf").id)
        }
        inquiry.registerTargetAppReader("observe_fixture", "Read synthetic fixture", target,
            available = { true }, awaitRead = {
                {
                    buildJsonObject {
                        put("status", "waiting_for_user")
                        put("reason", "verification_code")
                        put("app", target.packageName)
                    }
                }
            })
        Robolectric.buildActivity(Activity::class.java).setup().use { screen ->
            inquiry.tools.hostUi.attach(screen.get())
            Session(TaskConsumer(), NativeTasks(inquiry)).use { native ->
                for ((action, kind) in listOf(
                    "share_text" to HostUiKind.DataTransferApproval,
                    "share_file" to HostUiKind.DataTransferApproval,
                    "pick_content" to HostUiKind.FileSelection,
                    "observe_fixture" to HostUiKind.SensitiveScreen,
                )) {
                    val inputs = Json.encodeToString(TaskRequest(action, "fixture", allowedApps = setOf(target.packageName)))
                    val id = native.reply(Command.Submit, input = inputs).text("taskId")
                    val task = checkNotNull(inquiry.get(id))
                    native.start(Command.Observe, id).use { observer ->
                        assertMessage(observer.next(), "snapshot", id)
                        clickSdkButton("Grant access")
                        clickSdkButton(if (kind == HostUiKind.SensitiveScreen) "Read once" else "Switch apps")
                        awaitMain { task.state.value.pendingHostUi?.kind == kind }
                        val pending = checkNotNull(task.state.value.pendingHostUi)
                        val event = generateSequence { observer.until("hostUiRequested") }
                            .first { it.getValue("request").jsonObject.text("kind") == kind.name }
                        assertMessage(event, "hostUiRequested", id)
                        assertEquals(pending, Json.decodeFromJsonElement<HostUiRequest>(event.getValue("request")))
                        assertMessage(native.reply(Command.Approval, id, pending.id, allow("Once")), "noLongerPending", id)
                        assertEquals(pending, task.state.value.pendingHostUi)
                        val launch = shadowOf(screen.get()).nextStartedActivity
                        if (kind == HostUiKind.FileSelection) {
                            assertEquals("io.github.inquirydev.DocumentPickerActivity", launch?.component?.className)
                        } else {
                            assertNull(launch)
                        }
                        assertMessage(native.reply(Command.Cancel, id), "cancelled", id)
                        awaitMain { task.state.value.result == TaskResult.Cancelled }
                        assertMessage(observer.until("finished"), "finished", id)
                        observer.released()
                        assertNull(shadowOf(screen.get()).nextStartedActivity)
                    }
                }
            }
            inquiry.tools.hostUi.detach(screen.get())
        }
    }

    private suspend fun clickSdkButton(label: String) {
        fun find(view: View): Button? = when {
            view is Button && view.text == label -> view
            view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
            else -> null
        }
        var button: Button? = null
        awaitMain {
            button = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }?.window?.decorView?.let(::find)
            button != null
        }
        assertTrue(checkNotNull(button).performClick())
    }

    private suspend fun awaitMain(ready: () -> Boolean) = withTimeout(8_000) {
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (ready()) break
            delay(5)
        }
    }

    private enum class Command { Submit, FollowUp, Observe, Record, Result, Cancel, Answer, Approval }

    private class Session(private val consumer: TaskConsumer, adapter: NativeTasks) : AutoCloseable {
        val id = consumer.open(adapter).also { check(it != 0L) }
        fun start(
            command: Command,
            task: String? = null,
            request: String? = null,
            input: String? = null,
            stopInCallback: Boolean = false,
        ) = Stream(
            consumer,
            consumer.launch(
                id, command.ordinal, task?.encodeToByteArray(), request?.encodeToByteArray(),
                input?.encodeToByteArray(), stopInCallback,
            ).also { check(it != 0L) },
        )

        fun reply(command: Command, task: String? = null, request: String? = null, input: String? = null) =
            start(command, task, request, input).use {
                val message = it.next()
                it.released()
                assertNull(it.take())
                message
            }

        override fun close() = consumer.close(id)
    }

    private class Stream(private val consumer: TaskConsumer, val handle: Long) : AutoCloseable {
        fun take(): JsonObject? = consumer.take(handle)?.let { Json.parseToJsonElement(it.decodeToString()).jsonObject }
        fun next(): JsonObject {
            val deadline = System.nanoTime() + 8_000_000_000L
            while (System.nanoTime() < deadline) {
                take()?.let { return it }
                if (consumer.releases(handle) != 0) {
                    return checkNotNull(take()) { "Native stream closed before the expected message" }
                }
                Thread.sleep(5)
            }
            error("Timed out waiting for a native Task message")
        }

        fun until(kind: String): JsonObject {
            while (true) {
                val next = next()
                if (next.text("kind") == kind) return next
            }
        }

        fun released() {
            val deadline = System.nanoTime() + 8_000_000_000L
            while (consumer.releases(handle) == 0 && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(1, consumer.releases(handle))
        }

        fun stop(): Boolean = consumer.stop(handle)
        override fun close() = consumer.dispose(handle)
    }

    private companion object {
        fun request(instruction: String) = Json.encodeToString(TaskRequest(instruction, "fixture"))
        fun allow(scope: String) = """{"kind":"allow","scope":"$scope"}"""
        fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
        fun assertMessage(message: JsonObject, kind: String, taskId: String) {
            assertEquals("1", message.text("version"))
            assertEquals(kind, message.text("kind"))
            assertEquals(taskId, message.text("taskId"))
        }
    }
}
