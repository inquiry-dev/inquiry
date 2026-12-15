package io.github.inquirydev.nativebridge

import android.app.Activity
import io.github.inquirydev.Approval
import io.github.inquirydev.ApprovalScope
import io.github.inquirydev.ConversationFiles
import io.github.inquirydev.FileReadResult
import io.github.inquirydev.HostTools
import io.github.inquirydev.ToolFailure
import io.github.inquirydev.ToolRejection
import io.github.inquirydev.withHostUi
import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Pass this adapter to your JNI registration function to register in [registry]. */
class NativeHostTools(internal val registry: HostTools) {
    init {
        System.loadLibrary("inquiry")
    }
}

private object NativeBridge {
    private val nextCall = AtomicLong()
    private val calls = ConcurrentHashMap<Long, Call>()

    @JvmStatic
    fun register(
        adapter: Any?,
        name: ByteArray,
        description: ByteArray,
        schema: ByteArray,
        fixedMessage: ByteArray?,
        maximum: Int,
        timeoutMillis: Long,
        invoke: Long,
        approval: Long,
        userData: Long,
    ): Boolean {
        val registry = (adapter as? NativeHostTools)?.registry ?: return false
        val scope = when (maximum) {
            0 -> ApprovalScope.Once
            1 -> ApprovalScope.Task
            2 -> ApprovalScope.Always
            else -> return false
        }
        return try {
            val policy = when {
                fixedMessage != null -> Approval.Required(fixedMessage.utf8(), scope)
                approval != 0L -> Approval.Required(scope) { arguments ->
                    requireNotNull(approvalMessage(approval, userData, arguments.toString().encodeToByteArray())).utf8()
                }
                else -> null
            }
            val handler: suspend (JsonObject) -> JsonElement? = { arguments ->
                registry.withFileImports { files ->
                    runTool(invoke, userData, arguments.toString().encodeToByteArray(), registry, files)
                }
            }
            val timeout = if (timeoutMillis == 0L) 60_000 else timeoutMillis
            if (policy == null) {
                registry.register(name.utf8(), description.utf8(), schema.utf8(), Approval.None, timeout, handler)
            } else {
                registry.register(name.utf8(), description.utf8(), schema.utf8(), policy, timeout, handler)
            }
            true
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: CharacterCodingException) {
            false
        }
    }

    @JvmStatic
    fun remove(adapter: Any?, name: ByteArray): Boolean =
        (adapter as? NativeHostTools)?.registry?.remove(name.utf8()) ?: false

    private suspend fun runTool(
        invoke: Long,
        userData: Long,
        arguments: ByteArray,
        registry: HostTools,
        files: ConversationFiles,
    ): JsonElement? = coroutineScope {
        val id = nextCall.incrementAndGet()
        check(id > 0) { "Native call identifiers exhausted" }
        val call = Call(this, registry, files)
        calls[id] = call
        try {
            if (call.result.isActive) invokeTool(invoke, userData, id, arguments)
            call.result.await().value()
        } finally {
            calls.remove(id)
            withContext(NonCancellable) {
                call.fileOperations.cancel()
                call.finishPicker()
                call.fileOperations.join()
            }
            coroutineContext.cancelChildren()
        }
    }

    private class Call(val scope: CoroutineScope, val registry: HostTools, val files: ConversationFiles) {
        val result = CompletableDeferred<Report>(scope.coroutineContext.job)
        val fileOperations = SupervisorJob(scope.coroutineContext.job)
        val uiRequests = Mutex()
        private val pickerLock = Any()
        private var picker: Picker? = null

        private class Picker(val job: Job) {
            var delivering = false
        }

        fun requestPicker(id: Long, mimeType: String, callback: Long, data: Long, release: Long): Boolean {
            val request = synchronized(pickerLock) {
                if (!result.isActive || picker != null) return false
                val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    if (!result.isActive) return@launch
                    val selection = registry.withFileImports {
                        val selection = uiRequests.withLock {
                            if (!result.isActive) throw CancellationException("Native call ended")
                            selectFile(mimeType)
                        }
                        currentCoroutineContext().ensureActive()
                        synchronized(pickerLock) {
                            // A report and a picker result can arrive from different threads.
                            if (!result.isActive) throw CancellationException("Native call ended")
                            checkNotNull(picker).delivering = true
                        }
                        selection
                    }
                    currentCoroutineContext().ensureActive()
                    deliverPick(callback, data, id, selection.status, selection.fileId)
                }
                Picker(job).also { picker = it }
            }
            request.job.invokeOnCompletion {
                synchronized(pickerLock) { picker = null }
                if (release != 0L) releaseData(release, data)
            }
            request.job.start()
            return true
        }

        suspend fun finishPicker() {
            val (job, delivering) = synchronized(pickerLock) {
                val request = picker ?: return
                request.job to request.delivering
            }
            if (!delivering) job.cancel()
            // A callback may have reported success itself. Let its delivered import
            // join the call transaction before committing that transaction.
            job.join()
        }

        private suspend fun selectFile(mimeType: String): PickResult = try {
            val file = registry.pickFile(mimeType)
            if (file == null) PickResult(PICK_CANCELLED)
            else PickResult(PICK_COMPLETED, file.id.encodeToByteArray())
        } catch (_: ToolRejection) {
            PickResult(PICK_FAILED)
        } catch (_: ToolFailure) {
            PickResult(PICK_FAILED)
        }

        fun <T> fileOperation(block: suspend CoroutineScope.() -> T): T {
            check(result.isActive)
            return runBlocking(scope.coroutineContext.minusKey(ContinuationInterceptor) + fileOperations) {
                ensureActive()
                block()
            }
        }
    }

    private const val PICK_COMPLETED = 0
    private const val PICK_CANCELLED = 1
    private const val PICK_FAILED = 2
    private class PickResult(val status: Int, val fileId: ByteArray? = null)

    private class Report(val success: Boolean, val data: ByteArray?) {
        fun value(): JsonElement? {
            if (data == null) return null
            val text = try {
                data.utf8()
            } catch (_: CharacterCodingException) {
                throw ToolFailure("Invalid UTF-8 from native tool")
            }
            if (!success) throw ToolFailure(text.ifBlank { "Native tool failed" })
            return try {
                Json.parseToJsonElement(text)
            } catch (_: IllegalArgumentException) {
                throw ToolFailure("Invalid native tool result")
            }
        }
    }

    @JvmStatic
    fun report(id: Long, success: Boolean, data: ByteArray?): Boolean =
        calls[id]?.result?.complete(Report(success, data)) == true

    @JvmStatic
    fun isCancelled(id: Long): Boolean = calls[id]?.result?.isActive != true

    @JvmStatic
    fun requestPickFile(id: Long, mimeType: ByteArray, callback: Long, data: Long, release: Long): Boolean {
        val call = calls[id] ?: return false
        val mime = try {
            mimeType.utf8()
        } catch (_: CharacterCodingException) {
            return false
        }
        return call.requestPicker(id, mime, callback, data, release)
    }

    @JvmStatic
    fun importFile(id: Long, source: Int, name: ByteArray, mimeType: ByteArray, output: ByteArray): Boolean {
        val call = calls[id] ?: return false
        return try {
            call.fileOperation {
                val file = call.files.create(name.utf8(), mimeType.utf8()) { destination ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        ensureActive()
                        val count = readFd(source, buffer)
                        if (count == -2) continue // Poll timed out or was interrupted.
                        if (count < 0) throw IOException("Could not read source descriptor")
                        if (count == 0) break
                        destination.write(buffer, 0, count)
                    }
                }
                file.id.encodeToByteArray().copyInto(output)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    @JvmStatic
    fun openFile(id: Long, fileId: ByteArray): Int {
        val call = calls[id] ?: return -1
        var opened = -1
        return try {
            call.fileOperation {
                val file = call.files.openRead(fileId.utf8()) as? FileReadResult.Opened
                    ?: return@fileOperation -1
                file.stream.use { input ->
                    val spool = File.createTempFile("inquiry-read-", ".tmp")
                    try {
                        val writer = openSpool(spool.path, true)
                        if (writer < 0) throw IOException("Could not stage file")
                        try {
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (!writeFd(writer, buffer, count)) throw IOException("Could not stage file")
                            }
                        } finally {
                            closeFd(writer)
                        }
                        opened = openSpool(spool.path, false)
                        ensureActive()
                        opened
                    } finally {
                        spool.delete()
                    }
                }
            }
        } catch (_: Exception) {
            if (opened >= 0) closeFd(opened)
            -1
        }
    }

    @JvmStatic
    fun releaseFile(id: Long, fileId: ByteArray): Boolean {
        val call = calls[id] ?: return false
        return try {
            call.fileOperation { call.files.release(fileId.utf8()) }
        } catch (_: Exception) {
            false
        }
    }

    @JvmStatic
    fun requestUi(id: Long, callback: Long, data: Long, release: Long): Boolean {
        val call = calls[id] ?: return false
        if (!call.result.isActive) return false
        val job = call.scope.launch(start = CoroutineStart.LAZY) {
            call.uiRequests.withLock {
                if (!call.result.isActive) return@launch
                withHostUi { activity ->
                    if (call.result.isActive) {
                        try {
                            showUi(callback, data, activity)
                        } catch (_: Exception) {
                            call.result.complete(Report(false, "Native Host UI callback failed".encodeToByteArray()))
                        }
                    }
                }
            }
        }
        if (release != 0L) job.invokeOnCompletion { releaseData(release, data) }
        job.start()
        return true
    }

    @JvmStatic private external fun invokeTool(callback: Long, data: Long, id: Long, arguments: ByteArray)
    @JvmStatic private external fun approvalMessage(callback: Long, data: Long, arguments: ByteArray): ByteArray?
    @JvmStatic private external fun showUi(callback: Long, data: Long, activity: Activity)
    @JvmStatic private external fun releaseData(release: Long, data: Long)
    @JvmStatic private external fun deliverPick(callback: Long, data: Long, id: Long, status: Int, fileId: ByteArray?)
    @JvmStatic private external fun readFd(fd: Int, buffer: ByteArray): Int
    @JvmStatic private external fun writeFd(fd: Int, buffer: ByteArray, count: Int): Boolean
    @JvmStatic private external fun openSpool(path: String, writable: Boolean): Int
    @JvmStatic private external fun closeFd(fd: Int)

    private fun ByteArray.utf8() = decodeToString(throwOnInvalidSequence = true)
}
