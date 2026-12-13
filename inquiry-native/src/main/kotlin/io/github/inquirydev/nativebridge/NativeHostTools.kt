package io.github.inquirydev.nativebridge

import android.app.Activity
import io.github.inquirydev.Approval
import io.github.inquirydev.ApprovalScope
import io.github.inquirydev.HostTools
import io.github.inquirydev.ToolFailure
import io.github.inquirydev.withHostUi
import java.nio.charset.CharacterCodingException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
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
                runTool(invoke, userData, arguments.toString().encodeToByteArray())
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

    private suspend fun runTool(invoke: Long, userData: Long, arguments: ByteArray): JsonElement? = coroutineScope {
        val id = nextCall.incrementAndGet()
        check(id > 0) { "Native call identifiers exhausted" }
        val call = Call(this)
        calls[id] = call
        try {
            if (call.result.isActive) invokeTool(invoke, userData, id, arguments)
            call.result.await().value()
        } finally {
            calls.remove(id)
            coroutineContext.cancelChildren()
        }
    }

    private class Call(val scope: CoroutineScope) {
        val result = CompletableDeferred<Report>(scope.coroutineContext.job)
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

    private fun ByteArray.utf8() = decodeToString(throwOnInvalidSequence = true)
}
