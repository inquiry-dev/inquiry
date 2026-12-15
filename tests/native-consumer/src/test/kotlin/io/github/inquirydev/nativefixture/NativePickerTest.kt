package io.github.inquirydev.nativefixture

import android.app.Activity
import android.app.Dialog
import android.app.NotificationManager
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.inquirydev.FileReadResult
import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.HostUiKind
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.TaskHandle
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.WaitReason
import io.github.inquirydev.nativebridge.NativeHostTools
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26], manifest = Config.NONE)
class NativePickerTest {
    @get:Rule val directory = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val uri = Uri.parse("content://test.native.picker/private")
    private val target = ComponentName("test.native.documents", "test.native.documents.Picker")
    private lateinit var probe: PickerProbe
    private lateinit var inquiry: Inquiry
    private lateinit var source: File
    private val tasks = mutableListOf<TaskHandle>()
    private val notifications get() = app.getSystemService(NotificationManager::class.java)

    @Before
    fun preparePickerAndNativeTool() {
        installActivities()
        source = directory.newFile()
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/pdf"
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?,
                selectionArgs: Array<out String>?) = 0
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = uri.authority })
        ShadowContentResolver.registerProviderInternal(uri.authority, provider)
        inquiry = Inquiry(app, mapOf("picker" to {
            ToolModelClient { request, emit ->
                if (request.history.isEmpty()) {
                    emit(ModelOutput.Call(ToolCall("pick", "native_pick_pdf", "{}")))
                } else {
                    val result = request.history.single().result
                    emit(ModelOutput.Text(result.error ?: result.value.toString()))
                }
                TokenUsage(1, 1)
            }
        }), directory.newFolder("records"))
        val registry = NativeHostTools(inquiry.tools)
        probe = PickerProbe()
        assertTrue(probe.register(registry))
    }

    @After
    fun cancelUnfinishedTasks() {
        for (task in tasks) {
            if (task.state.value.result == null) runBlocking { inquiry.cancel(task.id) }
        }
        await { tasks.all { it.state.value.result != null } }
    }

    @Test
    fun backgroundRequestReturnsToCAndOnlyLaunchesAfterForegroundGrantAndTakeover() {
        val previous = probe.queued()
        val callbacks = probe.callbacks()
        val releases = probe.releases()
        val task = submit()
        await { probe.queued() != previous && task.state.value.pendingHostUi?.kind == HostUiKind.Foreground }
        await { notifications.activeNotifications.size == 1 }
        assertNull(shadowOf(app).nextStartedActivity)
        assertFalse(probe.requestAgain(probe.queued()))
        assertEquals(callbacks, probe.callbacks())

        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            inquiry.tools.hostUi.attach(host.get())
            val grant = dialog("Target App Grant")
            assertNull(shadowOf(host.get()).nextStartedActivity)
            grant.click("Grant access")
            openPicker(host.get(), task).use { (relay, picker) ->
                // The tool's 1.5-second timeout does not run while selection is pending.
                Thread.sleep(1_800)
                assertNull(task.state.value.result)
                assertEquals(callbacks, probe.callbacks())
                assertTrue(notifications.activeNotifications.isEmpty())
                shadowOf(relay.get()).receiveResult(picker, Activity.RESULT_CANCELED, Intent())
                val result = completed(task)
                assertEquals("\"cancelled\"", result.text)
                assertTrue(result.fileIds.isEmpty())
            }
        }
        await { probe.releases() == releases + 1 }
        assertEquals(callbacks + 1, probe.callbacks())
        assertFalse(probe.requestAgain(probe.queued()))
        assertEquals(releases + 1, probe.releases())
    }

    @Test
    fun selectionReadsThroughARealNativeDescriptorAndReselectionKeepsBothVersions() {
        val released = probe.releases()
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            inquiry.tools.hostUi.attach(host.get())
            val first = submit()
            val firstBytes = "%PDF-1.4\nfirst\n%%EOF\n"
            val firstId = select(host.get(), first, firstBytes)
            val second = (runBlocking { inquiry.followUp(first.id, request()) } as FollowUpResult.Started).task
                .also(tasks::add)
            val secondBytes = "%PDF-1.4\nsecond\n%%EOF\n"
            val secondId = select(host.get(), second, secondBytes)
            assertNotEquals(firstId, secondId)
            val files = inquiry.conversations.files(first.conversationId)
            assertEquals(firstBytes, runBlocking { (files.openRead(firstId) as FileReadResult.Opened).stream }
                .bufferedReader().use { it.readText() })
            assertEquals(secondBytes, runBlocking { (files.openRead(secondId) as FileReadResult.Opened).stream }
                .bufferedReader().use { it.readText() })
            val unrelated = submit(request().copy(allowedApps = emptySet()))
            completed(unrelated)
            assertEquals(FileReadResult.Unavailable,
                runBlocking { inquiry.conversations.files(unrelated.conversationId).openRead(secondId) })
            assertTrue(runBlocking { inquiry.authorizations.list() }.none { it.toolName == "share_file" })
        }
        await { probe.releases() == released + 3 }
    }

    @Test
    fun cancelledTaskDropsLateAndroidResultAndReleasesDataWithoutCallingC() {
        val callbacks = probe.callbacks()
        val releases = probe.releases()
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            inquiry.tools.hostUi.attach(host.get())
            val task = submit()
            dialog("Target App Grant").click("Grant access")
            openPicker(host.get(), task).use { (relay, picker) ->
                val call = probe.queued()
                assertTrue(runBlocking { inquiry.cancel(task.id) })
                await { task.state.value.result == TaskResult.Cancelled && probe.releases() == releases + 1 }
                assertTrue(relay.get().isFinishing)
                shadowOf(relay.get()).receiveResult(picker, Activity.RESULT_OK, documentResult())
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(probe.report(call))
                assertEquals(TaskResult.Cancelled, task.state.value.result)
                assertNull(task.state.value.pendingHostUi)
                assertEquals(callbacks, probe.callbacks())
                assertEquals(releases + 1, probe.releases())
            }
        }
    }

    @Test
    fun toolCanFinishWhileItsPickerIsOpenWithoutAttachingALateFile() {
        val callbacks = probe.callbacks()
        val releases = probe.releases()
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            inquiry.tools.hostUi.attach(host.get())
            val task = submit()
            dialog("Target App Grant").click("Grant access")
            openPicker(host.get(), task).use { (relay, picker) ->
                assertTrue(probe.report(probe.queued()))
                val result = completed(task)
                assertEquals("\"continued\"", result.text)
                assertTrue(result.fileIds.isEmpty())
                assertTrue(relay.get().isFinishing)
                shadowOf(relay.get()).receiveResult(picker, Activity.RESULT_OK, documentResult())
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(callbacks, probe.callbacks())
                await { probe.releases() == releases + 1 }
            }
        }
    }

    @Test
    fun nativePickerCannotRunWhenTheTaskAllowsOnlyOtherIntegrations() {
        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            inquiry.tools.hostUi.attach(host.get())
            val task = submit(request().copy(integrations = setOf("track_order")))
            await { task.state.value.pendingHostUi != null || task.state.value.result != null }
            assertNull(task.state.value.pendingHostUi)
            val result = completed(task)
            assertEquals("\"failed\"", result.text)
            assertTrue(result.fileIds.isEmpty())
            assertNull(shadowOf(host.get()).nextStartedActivity)
        }
    }

    @Test
    fun sdkRefusesOutOfScopePickerAndRevokedGrantWithoutIssuingAnId() {
        val blocked = submit(request().copy(allowedApps = emptySet()))
        assertEquals("\"failed\"", completed(blocked).text)
        assertNull(shadowOf(app).nextStartedActivity)

        Robolectric.buildActivity(Activity::class.java).setup().use { host ->
            inquiry.tools.hostUi.attach(host.get())
            val task = submit()
            dialog("Target App Grant").click("Grant access")
            openPicker(host.get(), task).use { (relay, picker) ->
                runBlocking {
                    val grant = inquiry.authorizations.list().single { it.targetPackage == target.packageName }
                    assertTrue(inquiry.authorizations.revoke(grant.id))
                }
                shadowOf(relay.get()).receiveResult(picker, Activity.RESULT_OK, documentResult())
                val result = completed(task)
                assertEquals("\"failed\"", result.text)
                assertTrue(result.fileIds.isEmpty())
            }
        }
    }

    private fun select(host: Activity, task: TaskHandle, bytes: String): String {
        source.writeText(bytes)
        dialog("Target App Grant").click("Grant access")
        openPicker(host, task).use { (relay, picker) ->
            shadowOf(relay.get()).receiveResult(picker, Activity.RESULT_OK, documentResult())
            val completed = completed(task)
            val result = Json.parseToJsonElement(completed.text).jsonObject
            assertEquals(bytes.encodeToByteArray().toHexString(), result.getValue("bytes").jsonPrimitive.content)
            return result.getValue("id").jsonPrimitive.content.also { assertEquals(listOf(it), completed.fileIds) }
        }
    }

    private fun request() = TaskRequest("Select a PDF", "picker", allowedApps = setOf(target.packageName))

    private fun submit(request: TaskRequest = request()) = inquiry.submit(request).also(tasks::add)

    private fun documentResult() = Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private fun openPicker(host: Activity, task: TaskHandle): PickerLaunch {
        val takeover = dialog("Screen Takeover")
        assertTrue(takeover.labels().any { it.text == target.packageName })
        val hostShadow = shadowOf(host)
        assertNull(hostShadow.nextStartedActivity)
        takeover.click("Switch apps")
        await { hostShadow.peekNextStartedActivity() != null }
        val intent = checkNotNull(hostShadow.nextStartedActivity)
        val type = Class.forName(checkNotNull(intent.component).className).asSubclass(Activity::class.java)
        // Robolectric records even the relay's startActivity in the shared for-result queue.
        assertEquals(intent, hostShadow.nextStartedActivityForResult?.intent)
        val relay = Robolectric.buildActivity(type, intent)
        try {
            // Make relay activation a separate main-loop turn so this also covers delayed dispatch.
            Handler(Looper.getMainLooper()).post { relay.setup() }
            await { hostShadow.peekNextStartedActivity() != null }
            val picker = checkNotNull(hostShadow.nextStartedActivity)
            val relayShadow = shadowOf(relay.get())
            assertEquals(picker, relayShadow.nextStartedActivityForResult?.intent)
            assertNull(hostShadow.nextStartedActivity)
            assertNull(relayShadow.nextStartedActivityForResult)
            assertEquals(target, picker.component)
            assertEquals(Intent.ACTION_GET_CONTENT, picker.action)
            assertEquals("application/pdf", picker.type)
            assertEquals(setOf(Intent.CATEGORY_OPENABLE), picker.categories)
            assertEquals(HostUiKind.FileSelection, runBlocking { inquiry.record(task.id) }!!.pendingHostUi?.kind)
            assertTrue(runBlocking { inquiry.traces.get(task.id) }!!.spans.any { it.waitReason == WaitReason.FileSelection })
            return PickerLaunch(relay, picker)
        } catch (failure: Throwable) {
            relay.use { throw failure }
        }
    }

    private data class PickerLaunch(val relay: ActivityController<out Activity>, val intent: Intent) : AutoCloseable {
        override fun close() = relay.close()
    }

    private fun completed(task: TaskHandle): TaskResult.Completed {
        await { task.state.value.result != null }
        return task.state.value.result as TaskResult.Completed
    }

    private fun dialog(title: String): Dialog {
        await { ShadowDialog.getLatestDialog()?.let { it.isShowing && it.labels().any { it.text == title } } == true }
        return ShadowDialog.getLatestDialog()
    }

    private fun Dialog.click(text: String) = assertTrue(labels().single { it.text == text }.performClick())

    private fun Dialog.labels(): List<TextView> {
        fun walk(view: View): List<TextView> = when (view) {
            is TextView -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { walk(view.getChildAt(it)) }
            else -> emptyList()
        }
        return walk(requireNotNull(window).decorView)
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Timed out waiting for native picker: ${tasks.map { it.state.value }}", condition())
    }

    @Suppress("DEPRECATION")
    private fun installActivities() {
        val manager = shadowOf(app.packageManager)
        val info = ApplicationInfo().apply {
            packageName = target.packageName
            uid = 10_001
            enabled = true
            nonLocalizedLabel = target.packageName
        }
        manager.installPackage(PackageInfo().apply {
            packageName = target.packageName
            applicationInfo = info
            signatures = arrayOf(Signature(byteArrayOf(1)))
        })
        manager.addOrUpdateActivity(ActivityInfo().apply {
            packageName = target.packageName
            name = target.className
            applicationInfo = info
            exported = true
            enabled = true
        })
        manager.addIntentFilterForActivity(target, IntentFilter(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addCategory(Intent.CATEGORY_OPENABLE)
            addDataType("application/pdf")
        })
        val launcher = ComponentName(app.packageName, Activity::class.java.name)
        manager.addOrUpdateActivity(ActivityInfo().apply {
            packageName = launcher.packageName
            name = launcher.className
            applicationInfo = app.applicationInfo
            exported = true
            enabled = true
        })
        manager.addIntentFilterForActivity(launcher, IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            addCategory(Intent.CATEGORY_DEFAULT)
        })
    }
}

private class PickerProbe {
    init { System.loadLibrary("inquiry_consumer") }

    external fun register(adapter: NativeHostTools): Boolean
    external fun queued(): Long
    external fun callbacks(): Int
    external fun releases(): Int
    external fun report(call: Long): Boolean
    external fun requestAgain(call: Long): Boolean
}
