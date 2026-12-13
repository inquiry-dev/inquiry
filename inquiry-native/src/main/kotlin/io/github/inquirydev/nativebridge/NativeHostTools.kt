package io.github.inquirydev.nativebridge

import android.app.Activity
import io.github.inquirydev.Approval
import io.github.inquirydev.ApprovalScope
import io.github.inquirydev.ConversationFiles
import io.github.inquirydev.FileReadResult
import io.github.inquirydev.HostTools
import io.github.inquirydev.ToolFailure
import io.github.inquirydev.withHostUi
import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Pass this adapter to your JNI registration function to register in [registry]. */
class NativeHostTools(internal val registry: HostTools) {
    init {
        NativeBridge.load()
    }
}

private object NativeBridge {
    init {
        System.loadLibrary("inquiry")
    }

    fun load() = Unit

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
                    runTool(invoke, userData, arguments.toString().encodeToByteArray(), files)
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
        files: ConversationFiles,
    ): JsonElement? = coroutineScope {
        val id = nextCall.incrementAndGet()
        check(id > 0) { "Native call identifiers exhausted" }
        val call = Call(this, files)
        calls[id] = call
        try {
            if (call.result.isActive) invokeTool(invoke, userData, id, arguments)
            call.result.await().value()
        } finally {
            calls.remove(id)
            withContext(NonCancellable) { call.fileOperations.cancelAndJoin() }
            coroutineContext.cancelChildren()
        }
    }

    private class Call(val scope: CoroutineScope, val files: ConversationFiles) {
        val result = CompletableDeferred<Report>(scope.coroutineContext.job)
        val fileOperations = SupervisorJob(scope.coroutineContext.job)

        fun <T> fileOperation(block: suspend CoroutineScope.() -> T): T {
            check(result.isActive)
            return runBlocking(scope.coroutineContext.minusKey(ContinuationInterceptor) + fileOperations) {
                ensureActive()
                block()
            }
        }
    }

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
        if (release != 0L) job.invokeOnCompletion { releaseUi(release, data) }
        job.start()
        return true
    }

    @JvmStatic private external fun invokeTool(callback: Long, data: Long, id: Long, arguments: ByteArray)
    @JvmStatic private external fun approvalMessage(callback: Long, data: Long, arguments: ByteArray): ByteArray?
    @JvmStatic private external fun showUi(callback: Long, data: Long, activity: Activity)
    @JvmStatic private external fun releaseUi(release: Long, data: Long)
    @JvmStatic private external fun readFd(fd: Int, buffer: ByteArray): Int
    @JvmStatic private external fun writeFd(fd: Int, buffer: ByteArray, count: Int): Boolean
    @JvmStatic private external fun openSpool(path: String, writable: Boolean): Int
    @JvmStatic private external fun closeFd(fd: Int)

    private fun ByteArray.utf8() = decodeToString(throwOnInvalidSequence = true)
}
