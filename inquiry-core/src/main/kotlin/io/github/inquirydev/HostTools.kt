package io.github.inquirydev

import java.security.MessageDigest
import java.util.Base64
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

data class ToolDefinition(val name: String, val description: String, val schema: String)

/** Only include text that may be disclosed to the model. */
class ToolFailure(val publicReason: String) : Exception(publicReason)

/** A user refused the requested action. No private reason is sent to the model. */
class ToolRejection : Exception("User refused")

class HostTools internal constructor(
    private val conversations: Conversations?,
    private val urlTools: UrlTools?,
    private val documentTools: DocumentTools?,
) {
    constructor() : this(null, null, null)

    val hostUi = HostUi()

    /** Measures handler deadlines. Tests replace it with a clock they move. */
    internal var time: TimeSource = TimeSource.Monotonic

    /** File access for the currently executing handler in this registry. */
    suspend fun files(): ConversationFiles {
        val scope = currentCoroutineContext()[ToolFiles]
        check(scope?.registry === this) { "File access requires an active Host Tool handler" }
        return scope.files
    }

    /** Attach files created by [handle] only if it returns successfully. */
    suspend fun <T> withFileImports(handle: suspend (ConversationFiles) -> T): T =
        files().withImports { imports ->
            withContext(ToolFiles(this, imports)) { handle(imports) }
        }

    /** Import one document through the SDK's consented picker. Null means the user cancelled. */
    suspend fun pickFile(mimeType: String): FileRef? {
        val files = files()
        return (documentTools ?: throw ToolFailure("Document picker is unavailable")).pickFile(mimeType, files)
    }

    private class ToolFiles(val registry: HostTools, val files: ConversationFiles) :
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ToolFiles>
    }

    /** Register a screen observation. Only its latest successful value belongs in model context. */
    fun registerScreen(
        name: String,
        description: String,
        schema: String,
        approval: Approval = Approval.None,
        handler: suspend (JsonObject) -> JsonElement?,
    ) = add(name, description, schema, ApprovalPolicy(approval), true, DEFAULT_TOOL_TIMEOUT_MILLIS, handler = handler)

    @JvmSynthetic
    internal fun registerTargetAppReader(
        name: String,
        description: String,
        available: () -> Boolean,
        scope: TargetScreenScope,
        handler: suspend (JsonObject) -> JsonElement?,
    ) = registerScreenOperation(name, description, if (scope.overlay)
        """{"type":"object","additionalProperties":false,"properties":{"explanation":{"type":"string","description":"Optional explanation shown to the user as model text."}}}"""
        else """{"type":"object","additionalProperties":false}""",
        available, scope, handler)

    @JvmSynthetic
    internal fun registerScreenOperation(
        name: String,
        description: String,
        schema: String,
        available: () -> Boolean,
        scope: TargetScreenScope,
        handler: suspend (JsonObject) -> JsonElement?,
    ) = add(name, description, schema, ApprovalPolicy(Approval.None), true, DEFAULT_TOOL_TIMEOUT_MILLIS,
        available = available, targetScreen = scope, handler = handler)

    /** Remove a Host Tool registered by the app. SDK tools remain registered. */
    @Synchronized
    fun remove(name: String): Boolean = name !in builtIns && entries.remove(name) != null

    internal class Entry(
        val definition: ToolDefinition,
        val approval: ApprovalPolicy,
        val timeoutMillis: Long,
        val screen: Boolean,
        val handler: suspend (JsonObject) -> JsonElement?,
        val integration: RegisteredAppIntegration? = null,
        val available: () -> Boolean,
        val targetScreen: TargetScreenScope?,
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
    private val builtIns = run {
        urlTools?.install(this, documentTools)
        documentTools?.install(this)
        entries.toMap()
    }

    @PublishedApi
    internal fun <A : Any> registerAppIntegration(
        name: String,
        description: String,
        candidatePackages: Set<String>,
        result: ActivityResultSemantics,
        arguments: KSerializer<A>,
        prepare: (A) -> ActivityRequest,
    ) {
        val handoffs = checkNotNull(urlTools) { "App Integration requires an Android Inquiry instance" }
        require(name.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "Invalid App Integration name" }
        val packages = candidatePackages.toSet()
        require(packages.isNotEmpty() && packages.none(String::isBlank)) { "Declare candidate packages" }
        val descriptor = arguments.descriptor
        require(descriptor.kind == StructureKind.CLASS || descriptor.kind == StructureKind.OBJECT) {
            "App Integration arguments must be an object"
        }
        val resultDescription = when (result) {
            ActivityResultSemantics.Unconfirmed ->
                "Opening the screen returns unconfirmed. Ask the User to confirm any outcome later work depends on."
        }
        val integration = RegisteredAppIntegration(name, description, packages) { input ->
            try {
                prepare(Json.decodeFromJsonElement(arguments, input))
            } catch (_: IllegalArgumentException) {
                throw ToolFailure("Invalid arguments")
            }
        }
        add(name, "$description One-time approval is required. $resultDescription",
            descriptor.schema().toString(), ApprovalPolicy(Approval.None), false, DEFAULT_TOOL_TIMEOUT_MILLIS,
            integration = integration) { input -> handoffs.openIntegration(integration, input) }
    }

    @Synchronized
    internal fun appIntegration(name: String) = entries[name]?.integration

    inline fun <reified A : Any, reified R> register(
        name: String,
        description: String,
        approval: Approval = Approval.None,
        noinline handler: suspend (A) -> R,
    ) = registerTyped(name, description, approval, serializer<A>(), serializer<R>(), handler)

    inline fun <reified A : Any, reified R> register(
        name: String,
        description: String,
        approval: Approval = Approval.None,
        timeoutMillis: Long,
        noinline handler: suspend (A) -> R,
    ) = registerTyped(name, description, approval, serializer<A>(), serializer<R>(), handler, timeoutMillis)

    inline fun <reified A : Any, reified R> register(
        name: String,
        description: String,
        approval: ApprovalPolicy,
        noinline handler: suspend (A) -> R,
    ) = registerTyped(name, description, approval, serializer<A>(), serializer<R>(), handler)

    inline fun <reified A : Any, reified R> register(
        name: String,
        description: String,
        approval: ApprovalPolicy,
        timeoutMillis: Long,
        noinline handler: suspend (A) -> R,
    ) = registerTyped(name, description, approval, serializer<A>(), serializer<R>(), handler, timeoutMillis)

    // Existing compiled inline callers invoke this signature directly.
    @PublishedApi
    internal fun <A, R> registerTyped(
        name: String,
        description: String,
        approval: Approval,
        arguments: KSerializer<A>,
        result: KSerializer<R>,
        handler: suspend (A) -> R,
    ) = registerTyped(name, description, approval, arguments, result, handler, DEFAULT_TOOL_TIMEOUT_MILLIS)

    @PublishedApi
    internal fun <A, R> registerTyped(
        name: String,
        description: String,
        approval: Approval,
        arguments: KSerializer<A>,
        result: KSerializer<R>,
        handler: suspend (A) -> R,
        timeoutMillis: Long,
    ) = registerTyped(name, description, ApprovalPolicy(approval), arguments, result, handler, timeoutMillis)

    @PublishedApi
    internal fun <A, R> registerTyped(
        name: String,
        description: String,
        approval: ApprovalPolicy,
        arguments: KSerializer<A>,
        result: KSerializer<R>,
        handler: suspend (A) -> R,
    ) = registerTyped(name, description, approval, arguments, result, handler, DEFAULT_TOOL_TIMEOUT_MILLIS)

    @PublishedApi
    internal fun <A, R> registerTyped(
        name: String,
        description: String,
        approval: ApprovalPolicy,
        arguments: KSerializer<A>,
        result: KSerializer<R>,
        handler: suspend (A) -> R,
        timeoutMillis: Long,
    ) {
        val descriptor = arguments.descriptor
        require(descriptor.kind == StructureKind.CLASS || descriptor.kind == StructureKind.OBJECT) {
            "Host Tool arguments must be an object"
        }
        register(name, description, descriptor.schema().toString(), approval, timeoutMillis) { data ->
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
    ) = register(name, description, schema, approval, DEFAULT_TOOL_TIMEOUT_MILLIS, handler)

    fun register(
        name: String,
        description: String,
        schema: String,
        approval: Approval = Approval.None,
        timeoutMillis: Long,
        handler: suspend (JsonObject) -> JsonElement?,
    ) = register(name, description, schema, ApprovalPolicy(approval), timeoutMillis, handler)

    fun register(
        name: String,
        description: String,
        schema: String,
        approval: ApprovalPolicy,
        handler: suspend (JsonObject) -> JsonElement?,
    ) = register(name, description, schema, approval, DEFAULT_TOOL_TIMEOUT_MILLIS, handler)

    fun register(
        name: String,
        description: String,
        schema: String,
        approval: ApprovalPolicy,
        timeoutMillis: Long,
        handler: suspend (JsonObject) -> JsonElement?,
    ) = add(name, description, schema, approval, false, timeoutMillis, handler = handler)

    @Synchronized
    private fun add(
        name: String,
        description: String,
        schema: String,
        approval: ApprovalPolicy,
        screen: Boolean,
        timeoutMillis: Long,
        integration: RegisteredAppIntegration? = null,
        available: () -> Boolean = { true },
        targetScreen: TargetScreenScope? = null,
        handler: suspend (JsonObject) -> JsonElement?,
    ) {
        require(timeoutMillis > 0)
        require(name.isNotBlank() && name != askUserTool.name && name !in entries) {
            "Invalid, reserved or duplicate Host Tool name"
        }
        require(Json.parseToJsonElement(schema) is JsonObject)
        entries[name] = Entry(ToolDefinition(name, description, schema), approval, timeoutMillis, screen, handler,
            integration, available, targetScreen)
    }

    @Synchronized
    internal fun snapshot(
        request: TaskRequest,
        structured: Boolean,
        supportsImages: Boolean = false,
        resumingHandoffTool: String? = null,
    ): Map<String, Entry> {
        val offered = entries.filter { (name, entry) ->
            val integration = entry.integration != null || entry === builtIns[name]
            val target = entry.targetScreen
            name !in request.disabledHostTools &&
                (!integration || structured && (name == FIND_APPS || request.permitsIntegration(name))) &&
                (target == null || structured && target.canOffer(request, name) && (!target.screenshot || supportsImages)) &&
                ((name == resumingHandoffTool && target != null) || entry.available())
        }
        if (FIND_APPS !in builtIns || request.integrations == null || offered.any { (name, entry) ->
                name != FIND_APPS && (entry.integration != null || entry === builtIns[name])
            }) return offered
        return offered - FIND_APPS
    }

    internal suspend fun dispatch(
        task: TaskHandle,
        call: ToolCall,
        arguments: JsonObject,
        entry: Entry?,
    ): ToolResult {
        val name = call.name
        val resumingHandoff = entry?.targetScreen != null && task.checkpoint.sensitiveHandoff?.toolCallId == call.id
        if (entry == null || synchronized(this) { entries[name] !== entry } || (!resumingHandoff && !entry.available())) {
            return ToolResult(error = "Tool not found")
        }
        val action = name to arguments
        // A restarted handoff's arguments are redacted, so they cannot identify a refused call.
        if (!resumingHandoff && action in task.rejectedCalls) return ToolResult(error = "Rejected", rejected = true)
        val approval = entry.approval
        if (approval.mode == Approval.Required &&
            (task.checkpoint.renewApproval || !task.authorizations.allows(entry, task.id))
        ) {
            val message = try {
                approval.fixed ?: approval.message?.invoke(arguments) ?: entry.definition.description
            } catch (_: Exception) {
                return ToolResult(error = "Invalid arguments")
            }
            if (message.isBlank()) return ToolResult(error = "Invalid approval message")
            // Approval consumes the Task deadline. The handler's timeout starts in execute().
            val decision = task.requestApproval(call, message, entry) {
                synchronized(this) { entries[name] === entry }
            }
            if (decision == ApprovalDecision.Reject) {
                task.rejectedCalls += action
                return ToolResult(error = "Rejected", rejected = true)
            }
        }
        return task.trace.handler { execute(task, call, arguments, entry) }
    }

    private suspend fun execute(task: TaskHandle, call: ToolCall, arguments: JsonObject, entry: Entry): ToolResult {
        if (synchronized(this) { entries[call.name] !== entry }) return ToolResult(error = "Tool not found")
        if (!entry.screen) task.trace.toolDetail(TraceDetailKind.ToolArguments, arguments)
        currentCoroutineContext().ensureActive()
        task.markHandlerStarted(call)
        if (synchronized(this) { entries[call.name] !== entry }) return ToolResult(error = "Tool not found")
        val attachment = if (entry.targetScreen?.screenshot == true) ScreenAttachment() else null
        val result = try {
            runHandler(entry.timeoutMillis, time) {
                val files = conversations?.toolFiles(task, currentCoroutineContext().job)
                val context = (attachment ?: EmptyCoroutineContext) +
                    (files?.let { ToolFiles(this@HostTools, it) } ?: EmptyCoroutineContext)
                val value = if (context == EmptyCoroutineContext) entry.handler(arguments)
                else withContext(context) { entry.handler(arguments) }
                val refused = currentCoroutineContext()[HostUiCall]?.refused == true
                ToolResult(value, rejected = refused, screen = entry.screen)
            }
        } catch (error: TaskRecords.WriteFailure) {
            throw error
        } catch (expired: SensitiveHandoffExpired) {
            throw expired
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ToolFailure) {
            ToolResult(error = failure.publicReason)
        } catch (failure: ShareFailure) {
            failedShare(failure.reason)
        } catch (_: DataTransferRejected) {
            rejectedDataTransfer
        } catch (_: ToolRejection) {
            ToolResult(error = "User refused", rejected = true)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            ToolResult(error = "Internal tool error")
        }
        currentCoroutineContext().ensureActive()
        if (attachment != null && result.error == null) {
            currentCoroutineContext()[ModelScreens]?.image = attachment.image
        }
        if (!entry.screen && result.error == null) {
            result.value?.let { task.trace.toolDetail(TraceDetailKind.ToolResult, it) }
        }
        return result
    }
}

private val resultJson = Json { encodeDefaults = true }
private const val DEFAULT_TOOL_TIMEOUT_MILLIS = 60_000L
