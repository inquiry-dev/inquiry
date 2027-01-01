package io.github.inquirydev

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConversationFilesTest {
    @get:Rule val directory = TemporaryFolder()

    private fun open() = Inquiry(mapOf("local" to { ToolModelClient { _, _ -> TokenUsage(1, 1) } }), directory.root)

    @Test(timeout = 10000)
    fun createdFileSurvivesFollowUpAndReopeningWithinItsConversation() = runBlocking {
        val inquiry = open()
        val first = inquiry.submit(TaskRequest("Draft", "local"))
        first.awaitResult()
        val files = inquiry.conversations.files(first.conversationId)
        val ref = files.create("draft.txt", "text/plain") { it.write("Meeting notes".toByteArray()) }

        val reopened = open()
        val followUp = reopened.followUp(first.id, TaskRequest("Review", "local")) as FollowUpResult.Started
        assertTrue(followUp.task.awaitResult() is TaskResult.Completed)
        val reopenedFiles = reopened.conversations.files(followUp.task.conversationId)
        val opened = reopenedFiles.openRead(ref.id) as FileReadResult.Opened
        assertEquals("Meeting notes", opened.stream.bufferedReader().use { it.readText() })
        assertEquals(13L, ref.sizeBytes)

        val other = reopened.submit(TaskRequest("Other meeting", "local"))
        other.awaitResult()
        assertEquals(FileReadResult.Unavailable, reopened.conversations.files(other.conversationId).openRead(ref.id))
        assertTrue(reopenedFiles.release(ref.id))
        assertEquals(FileReadResult.Unavailable, files.openRead(ref.id))
    }

    @Test(timeout = 10000)
    fun closeRefusesRunningWaitingAndQueuedTasksThenPreservesHistory() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val model = ToolModelClient { input, emit ->
            if (input.instruction == "hold") {
                entered.complete(Unit)
                release.await()
            } else if (input.instruction == "wait" && input.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("question", "ask_user", """{"prompt":"Which draft?"}""")))
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { model }), directory.root)
        val hold = inquiry.submit(TaskRequest("hold", "local"))
        val queued = inquiry.submit(TaskRequest("wait", "local"))
        try {
            entered.await()
            val reopened = open()
            assertEquals(ConversationCloseResult.Unfinished, reopened.conversations.close(hold.conversationId))
            assertEquals(ConversationCloseResult.Unfinished, reopened.conversations.close(queued.conversationId))
            release.complete(Unit)
            queued.state.first { it.pendingQuestion != null }
            assertEquals(ConversationCloseResult.Unfinished, reopened.conversations.close(queued.conversationId))
            assertTrue(inquiry.cancel(queued.id))
            queued.awaitResult()
            val files = inquiry.conversations.files(queued.conversationId)
            val ref = files.create("draft.txt", "text/plain") { it.write(42) }
            val followUp = (inquiry.followUp(queued.id, TaskRequest("again", "local")) as FollowUpResult.Started).task
            assertTrue(followUp.awaitResult() is TaskResult.Completed)
            val stream = (files.openRead(ref.id) as FileReadResult.Opened).stream
            stream.use {
                assertEquals(ConversationCloseResult.Closed, reopened.conversations.close(queued.conversationId))
                assertEquals(42, it.read())
            }
            val afterClose = open()
            assertEquals(FileReadResult.Unavailable, afterClose.conversations.files(queued.conversationId).openRead(ref.id))
            assertEquals(FollowUpResult.Unavailable, afterClose.followUp(queued.id, TaskRequest("again", "local")))
            assertNotNull(afterClose.record(queued.id))
            assertNotNull(afterClose.record(followUp.id))
            assertNotNull(afterClose.traces.get(queued.id))
            assertNotNull(afterClose.traces.get(followUp.id))
            assertTrue(afterClose.conversations.deleteHistory(queued.conversationId))
            assertNull(inquiry.get(queued.id))
            assertNull(inquiry.get(followUp.id))
            assertNull("Deleting history erases the root Trace", afterClose.traces.get(queued.id))
            assertNull("Deleting history erases the follow-up Trace", afterClose.traces.get(followUp.id))
        } finally {
            release.complete(Unit)
            hold.awaitResult()
            inquiry.cancel(queued.id)
        }
        Unit
    }

    @Test(timeout = 10000)
    fun deletingTheLastRecordCleansUpItsManagedFile() = runBlocking {
        val inquiry = open()
        val task = inquiry.submit(TaskRequest("Draft", "local"))
        task.awaitResult()
        val files = inquiry.conversations.files(task.conversationId)
        val original = directory.newFile("external.txt").apply { writeText("Original") }
        val external = files.register(original, "text/plain")
        val managed = files.create("draft.txt", "text/plain") { it.write(42) }

        assertTrue(inquiry.delete(task.id))
        assertNull(open().record(task.id))
        assertNull(open().traces.get(task.id))
        assertEquals(FileReadResult.Unavailable, files.openRead(managed.id))
        assertEquals(FileReadResult.Unavailable, files.openRead(external.id))
        assertEquals("Original", original.readText())
        assertFalse("Deleting the last record must remove the managed bytes",
            directory.root.walkTopDown().any { it.isFile && it.name == "content" })
    }

    @Test(timeout = 10000)
    fun closeAndFollowUpHaveOnlyOneWinnerAcrossInquiryInstances() = runBlocking {
        val hold = CompletableDeferred<Unit>()
        val inquiry = open()
        val previous = inquiry.submit(TaskRequest("first", "local"))
        previous.awaitResult()
        val reopened = Inquiry(mapOf("local" to { ToolModelClient { _, _ -> hold.await(); TokenUsage(1, 1) } }), directory.root)
        try {
            coroutineScope {
                val close = async(Dispatchers.Default) { inquiry.conversations.close(previous.conversationId) }
                val followUp = async(Dispatchers.Default) { reopened.followUp(previous.id, TaskRequest("again", "local")) }
                when (val result = followUp.await()) {
                    is FollowUpResult.Started -> {
                        assertEquals(ConversationCloseResult.Unfinished, close.await())
                        hold.complete(Unit)
                        result.task.awaitResult()
                    }
                    else -> {
                        assertEquals(FollowUpResult.Unavailable, result)
                        assertEquals(ConversationCloseResult.Closed, close.await())
                    }
                }
            }
        } finally {
            hold.complete(Unit)
        }
        Unit
    }

    @Test(timeout = 10000)
    fun externalFileIsReadInPlaceAndAnInvalidIdCannotBeRebound() = runBlocking {
        val inquiry = open()
        val first = inquiry.submit(TaskRequest("Draft", "local"))
        first.awaitResult()
        val original = directory.newFile("external.txt")
        original.writeText("version one")
        val files = inquiry.conversations.files(first.conversationId)
        val ref = files.register(original, "text/plain")
        assertEquals("external.txt", ref.name)

        original.writeText("version two")
        val reopened = open()
        val child = reopened.followUp(first.id, TaskRequest("Review", "local")) as FollowUpResult.Started
        assertTrue(child.task.awaitResult() is TaskResult.Completed)
        val reopenedFiles = reopened.conversations.files(child.task.conversationId)
        val opened = reopenedFiles.openRead(ref.id) as FileReadResult.Opened
        assertEquals("version two", opened.stream.bufferedReader().use { it.readText() })
        assertTrue(original.delete())
        assertEquals(FileReadResult.NeedsReselection, reopenedFiles.openRead(ref.id))

        original.writeText("reselected")
        assertEquals(FileReadResult.NeedsReselection, open().conversations.files(first.conversationId).openRead(ref.id))
        val replacement = files.register(original, "text/plain")
        assertTrue(replacement.id != ref.id)
        assertTrue(files.release(ref.id))
        assertEquals(FileReadResult.Unavailable, files.openRead(ref.id))
        assertEquals(ConversationCloseResult.Closed, reopened.conversations.close(first.conversationId))
        assertEquals(FileReadResult.Unavailable, files.openRead(replacement.id))
        assertEquals("reselected", original.readText())
    }

    @Serializable
    private data class FileArgs(val id: String)

    @Serializable
    private object NoArgs

    @Test(timeout = 10000)
    fun toolCanCreateAndReadFilesInItsActiveConversation() = runBlocking {
        val firstModel = ToolModelClient { input, emit ->
            if (input.history.isEmpty()) emit(ModelOutput.Call(ToolCall("make", "draft", "{}")))
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { firstModel }), directory.root)
        inquiry.tools.register<NoArgs, FileRef>("draft", "Draft a file") {
            inquiry.tools.files().create("content://private/opaque-token", "text/plain") { output ->
                output.write("notes".toByteArray())
            }
        }
        val first = inquiry.submit(TaskRequest("Draft", "local"))
        val completed = first.awaitResult() as TaskResult.Completed
        val value = inquiry.record(first.id)!!.steps.flatMap { it.exchanges }.single().result.value!!.jsonObject
        assertEquals(setOf("id", "name", "mimeType", "sizeBytes"), value.keys)
        assertEquals(JsonPrimitive("file"), value["name"])
        assertEquals(listOf(value.getValue("id").jsonPrimitive.content), completed.fileIds)

        val reopened = Inquiry(mapOf("local" to {
            ToolModelClient { input, emit ->
                if (input.history.isEmpty()) {
                    val historicalRef = input.conversation.single().steps.flatMap { it.exchanges }
                        .single().result.value!!.jsonObject
                    val id = historicalRef.getValue("id").jsonPrimitive.content
                    emit(ModelOutput.Call(ToolCall("read", "read_draft", Json.encodeToString(FileArgs(id)))))
                } else {
                    emit(ModelOutput.Text(input.history.single().result.value!!.jsonPrimitive.content))
                }
                TokenUsage(1, 1)
            }
        }), directory.root)
        reopened.tools.register<FileArgs, String>("read_draft", "Read a draft") { args ->
            val input = reopened.tools.files().openRead(args.id) as FileReadResult.Opened
            input.stream.bufferedReader().use { it.readText() }
        }
        val child = reopened.followUp(first.id, TaskRequest("Read it", "local")) as FollowUpResult.Started
        val result = child.task.awaitResult() as TaskResult.Completed
        assertEquals("notes", result.text)
        assertTrue(result.fileIds.isEmpty())
    }

    @Test(timeout = 10000)
    fun cancellingToolDuringWriteDoesNotPublishAFile() = runBlocking {
        val wrote = CompletableDeferred<Unit>()
        val model = ToolModelClient { _, emit ->
            emit(ModelOutput.Call(ToolCall("make", "draft", "{}")))
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { model }), directory.root)
        inquiry.tools.register<NoArgs, FileRef>("draft", "Draft a file") {
            inquiry.tools.files().create("draft.txt", "text/plain") {
                it.write(42)
                wrote.complete(Unit)
                awaitCancellation()
            }
        }
        val task = inquiry.submit(TaskRequest("Draft", "local"))
        try {
            wrote.await()
            assertEquals(ConversationCloseResult.Unfinished, inquiry.conversations.close(task.conversationId))
            assertTrue(inquiry.cancel(task.id))
            assertEquals(TaskResult.Cancelled, task.awaitResult())
            assertTrue(inquiry.record(task.id)!!.steps.flatMap { it.exchanges }.isEmpty())
            assertEquals(ConversationCloseResult.Closed, inquiry.conversations.close(task.conversationId))
        } finally {
            inquiry.cancel(task.id)
        }
        Unit
    }

    @Test(timeout = 10000)
    fun closingWhileHostStreamsPreventsPublicationAndKeepsHistoryUntilDeletion() = runBlocking {
        val inquiry = open()
        val first = inquiry.submit(TaskRequest("Draft", "local"))
        first.awaitResult()
        val files = inquiry.conversations.files(first.conversationId)
        val wrote = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val writer = async(Dispatchers.Default) {
            runCatching {
                files.create("draft.txt", "text/plain") {
                    it.write(42)
                    wrote.complete(Unit)
                    finish.await()
                }
            }
        }
        try {
            wrote.await()
            assertFalse(open().conversations.deleteHistory(first.conversationId))
            assertEquals(ConversationCloseResult.Closed, open().conversations.close(first.conversationId))
        } finally {
            finish.complete(Unit)
        }
        assertTrue(writer.await().exceptionOrNull() is FileOperationException)
        assertNotNull(inquiry.record(first.id))
        assertTrue(inquiry.conversations.deleteHistory(first.conversationId))
        assertNull(open().record(first.id))
    }
}
