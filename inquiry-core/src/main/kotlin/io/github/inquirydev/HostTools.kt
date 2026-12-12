package io.github.inquirydev

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

data class ToolDefinition(val name: String, val description: String, val schema: String)

enum class Approval { None, Required }

/** Only include text that may be disclosed to the model. */
class ToolFailure(val publicReason: String) : Exception(publicReason)

class HostTools {
    /** Register a screen observation. Only its latest successful value belongs in model context. */
    fun registerScreen(
        name: String,
        description: String,
        schema: String,
        approval: Approval = Approval.None,
        handler: suspend (JsonObject) -> JsonElement?,
    ) = add(name, description, schema, approval, true, handler)

    @Synchronized
    fun remove(name: String): Boolean = entries.remove(name) != null

    internal class Entry(
        val definition: ToolDefinition,
        val approval: Approval,
        val screen: Boolean,
        val handler: suspend (JsonObject) -> JsonElement?,
    )

    private val entries = mutableMapOf<String, Entry>()

    inline fun <reified A : Any, reified R> register(
        name: String,
        description: String,
        approval: Approval = Approval.None,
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
    ) = add(name, description, schema, approval, false, handler)

    @Synchronized
    private fun add(
        name: String,
        description: String,
        schema: String,
        approval: Approval,
        screen: Boolean,
        handler: suspend (JsonObject) -> JsonElement?,
    ) {
        require(name.isNotBlank() && name !in entries) { "Invalid or duplicate Host Tool name" }
        require(Json.parseToJsonElement(schema) is JsonObject)
        entries[name] = Entry(ToolDefinition(name, description, schema), approval, screen, handler)
    }

    @Synchronized
    internal fun snapshot(disabled: Set<String>) = entries.filterKeys { it !in disabled }

    internal suspend fun execute(name: String, arguments: JsonObject, entry: Entry?): ToolResult {
        if (entry == null || synchronized(this) { entries[name] !== entry }) {
            return ToolResult(error = "Tool not found")
        }
        if (entry.approval == Approval.Required) return ToolResult(error = "Approval required")
        currentCoroutineContext().ensureActive()
        return try {
            ToolResult(entry.handler(arguments), screen = entry.screen)
        } catch (failure: ToolFailure) {
            ToolResult(error = failure.publicReason)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            ToolResult(error = "Internal tool error")
        }
    }
}

private val resultJson = Json { encodeDefaults = true }
