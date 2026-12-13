package io.github.inquirydev.host

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.inquirydev.ConversationCloseResult
import io.github.inquirydev.FileReadResult
import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolModelClient
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DocumentFilesTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun reopenedFollowUpChecksCurrentDocumentAccessAndReselectionGetsANewId() = runBlocking {
        val source = directory.newFile("source.txt").apply { writeText("first") }
        val provider = DocumentProvider(source)
        provider.attachInfo(RuntimeEnvironment.getApplication(), ProviderInfo().apply {
            authority = "inquiry.documents"
            exported = true
        })
        ShadowContentResolver.registerProviderInternal("inquiry.documents", provider)
        val uri = Uri.parse("content://inquiry.documents/private/document-id")
        val application = RuntimeEnvironment.getApplication()
        val records = directory.newFolder("records")
        fun open() = Inquiry(
            application,
            mapOf("local" to { ToolModelClient { _, _ -> TokenUsage(1, 1) } }),
            records,
        )
        val inquiry = open()
        val first = inquiry.submit(TaskRequest("Draft", "local"))
        first.awaitResult()
        val ref = inquiry.conversations.files(first.conversationId)
            .register(uri, "Notes.txt", "text/plain", persistReadPermission = true)
        assertNull(ref.sizeBytes)
        assertTrue(application.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission })

        source.writeText("updated")
        val reopened = open()
        val child = reopened.followUp(first.id, TaskRequest("Review", "local")) as FollowUpResult.Started
        assertTrue(child.task.awaitResult() is TaskResult.Completed)
        val files = reopened.conversations.files(child.task.conversationId)
        val opened = files.openRead(ref.id) as FileReadResult.Opened
        assertEquals("updated", opened.stream.bufferedReader().use { it.readText() })
        provider.allowed = false
        assertEquals(FileReadResult.NeedsReselection, files.openRead(ref.id))
        provider.allowed = true
        assertEquals(FileReadResult.NeedsReselection, open().conversations.files(first.conversationId).openRead(ref.id))
        val reselected = files.register(uri, "Notes.txt", "text/plain")
        assertNotEquals(ref.id, reselected.id)
        assertEquals(ConversationCloseResult.Closed, reopened.conversations.close(first.conversationId))
        assertEquals(FileReadResult.Unavailable, files.openRead(reselected.id))
        assertTrue(application.contentResolver.persistedUriPermissions.any { it.uri == uri })
        assertEquals("updated", source.readText())
    }

    private class DocumentProvider(private val source: File) : ContentProvider() {
        @Volatile var allowed = true

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (!allowed) throw SecurityException("Permission revoked for $uri")
            return ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun onCreate() = true
        override fun getType(uri: Uri) = "text/plain"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }
}
