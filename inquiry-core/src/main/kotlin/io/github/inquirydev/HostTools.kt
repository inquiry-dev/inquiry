package io.github.inquirydev

import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

data class ToolDefinition(val name: String, val description: String, val schema: String)

/** Only include text that may be disclosed to the model. */
class ToolFailure(val publicReason: String) : Exception(publicReason)

class HostTools {
    @Synchronized
    fun remove(name: String): Boolean = entries.remove(name) != null

    internal class Entry(
        val definition: ToolDefinition,
        val approval: ApprovalPolicy,
        val handler: suspend (JsonObject) -> JsonElement?,
    ) {
        // Changes to the advertised contract or fixed consequence require a fresh choice.
        val approvalKey by lazy {
            val contract = Json.encodeToString(
                listOf(definition.name, definition.description, definition.schema, approval.fixed),
            )
            Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(contract.toByteArray()))
        }
    }

    private val entries = mutableMapOf<String, Entry>()

    inline fun <reified A : Any, reified R> register(
        name: String,
        description: String,
        approval: Approval = Approval.None,
        noinline handler: suspend (A) -> R,
    ) = registerTyped(name, description, approval, serializer<A>(), serializer<R>(), handler)

    inline fun <reified A : Any, reified R> register(
        name: String,
        description: String,
        approval: ApprovalPolicy,
        noinline handler: suspend (A) -> R,
    ) = registerTyped(name, description, approval, serializer<A>(), serializer<R>(), handler)

    @PublishedApi
    internal fun <A, R> registerTyped(
        name: String,
        description: String,
        approval: Approval,
        arguments: KSerializer<A>,
        result: KSerializer<R>,
        handler: suspend (A) -> R,
    ) = registerTyped(name, description, ApprovalPolicy(approval), arguments, result, handler)

    @PublishedApi
    internal fun <A, R> registerTyped(
        name: String,
        description: String,
        approval: ApprovalPolicy,
        arguments: KSerializer<A>,
        result: KSerializer<R>,
        handler: suspend (A) -> R,
    ) {
        val descriptor = arguments.descriptor
        require(descriptor.kind == StructureKind.CLASS || descriptor.kind == StructureKind.OBJECT) {
            "Host Tool arguments must be an object"
        }
        register(name, description, descriptor.schema().toString(), approval) { data ->
            val decoded = try {
                Json.decodeFromJsonElement(arguments, data)
            } catch (_: IllegalArgumentException) {
                throw ToolFailure("Invalid arguments")
            }
            val value = handler(decoded)
            if (value === Unit) null else resultJson.encodeToJsonElement(result, value)
        }
    }

    fun register(
        name: String,
        description: String,
        schema: String,
        approval: Approval = Approval.None,
        handler: suspend (JsonObject) -> JsonElement?,
    ) = register(name, description, schema, ApprovalPolicy(approval), handler)

    @Synchronized
    fun register(
        name: String,
        description: String,
        schema: String,
        approval: ApprovalPolicy,
        handler: suspend (JsonObject) -> JsonElement?,
    ) {
        require(name.isNotBlank() && name != askUserTool.name && name !in entries) {
            "Invalid, reserved or duplicate Host Tool name"
        }
        require(Json.parseToJsonElement(schema) is JsonObject)
        entries[name] = Entry(ToolDefinition(name, description, schema), approval, handler)
    }

    @Synchronized
    internal fun snapshot(disabled: Set<String>) = entries.filterKeys { it !in disabled }

    internal suspend fun dispatch(
        task: TaskHandle,
        call: ToolCall,
        arguments: JsonObject,
        entry: Entry?,
    ): ToolResult {
        val name = call.name
        if (entry == null || synchronized(this) { entries[name] !== entry }) {
            return ToolResult(error = "Tool not found")
        }
        val action = name to arguments
        if (action in task.rejectedCalls) return ToolResult(error = "Rejected", rejected = true)
        val approval = entry.approval
        if (approval.mode == Approval.Required && !task.authorizations.allows(entry, task.id)) {
            val message = try {
                approval.fixed ?: approval.message?.invoke(arguments) ?: entry.definition.description
            } catch (_: Exception) {
                return ToolResult(error = "Invalid arguments")
            }
            if (message.isBlank()) return ToolResult(error = "Invalid approval message")
            val decision = task.requestApproval(call, message, entry) {
                synchronized(this) { entries[name] === entry }
            }
            if (decision == ApprovalDecision.Reject) {
                task.rejectedCalls += action
                return ToolResult(error = "Rejected", rejected = true)
            }
        }
        return execute(name, arguments, entry)
    }

    private suspend fun execute(name: String, arguments: JsonObject, entry: Entry): ToolResult {
        if (synchronized(this) { entries[name] !== entry }) return ToolResult(error = "Tool not found")
        currentCoroutineContext().ensureActive()
        return try {
            ToolResult(entry.handler(arguments))
        } catch (failure: ToolFailure) {
            ToolResult(error = failure.publicReason)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            ToolResult(error = "Internal tool error")
        }
    }
}

private val resultJson = Json { encodeDefaults = true }
