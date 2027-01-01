@file:OptIn(
    io.github.inquirydev.InternalScreenCaptureApi::class,
    io.github.inquirydev.InternalUiOperationApi::class,
)

package io.github.inquirydev

import android.content.ComponentName
import android.content.Context
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

sealed interface FollowUpResult {
    data class Started(val task: TaskHandle) : FollowUpResult
    data class NotLatest(val latestTaskId: String) : FollowUpResult
    data object Unfinished : FollowUpResult
    data object Unavailable : FollowUpResult
}

class Inquiry private constructor(
    private val context: Context?,
    modelClients: Map<String, () -> ModelClient>,
    recordDirectory: File?,
    fixedUrls: Set<String>,
    private val connectivity: Flow<Boolean>,
) {
    constructor(modelClients: Map<String, () -> ModelClient>, recordDirectory: File? = null) :
        this(null, modelClients, recordDirectory, emptySet(), flowOf(true))

    /** Supply a connectivity signal whose first value is the current availability. */
    constructor(
        modelClients: Map<String, () -> ModelClient>,
        recordDirectory: File? = null,
        connectivity: Flow<Boolean>,
    ) : this(null, modelClients, recordDirectory, emptySet(), connectivity)

    /** Enable Android content documents, picker tools and app handoffs for the Host App. */
    constructor(context: Context, modelClients: Map<String, () -> ModelClient>, recordDirectory: File? = null) :
        this(context, modelClients, emptySet(), recordDirectory)

    /** Enable opening these exact, developer-configured pages in addition to direct User URLs. */
    constructor(
        context: Context,
        modelClients: Map<String, () -> ModelClient>,
        fixedUrls: Set<String>,
        recordDirectory: File? = null,
    ) : this(context, modelClients, fixedUrls, recordDirectory, androidConnectivity(context.applicationContext))

    /** Enable Android tools with a Host-provided connectivity signal. */
    constructor(
        context: Context,
        modelClients: Map<String, () -> ModelClient>,
        fixedUrls: Set<String> = emptySet(),
        recordDirectory: File? = null,
        connectivity: Flow<Boolean>,
    ) : this(context.applicationContext, modelClients, recordDirectory, fixedUrls.toSet(), connectivity)

    /** Enable Android tools with a Host App supplied connectivity signal. */
    constructor(
        context: Context,
        modelClients: Map<String, () -> ModelClient>,
        recordDirectory: File? = null,
        connectivity: Flow<Boolean>,
    ) : this(context.applicationContext, modelClients, recordDirectory, emptySet(), connectivity)

    private val factories = modelClients.toMap()
    private val queue = TaskQueue.open(recordDirectory)
    val authorizations = queue.records.authorizations.forTargetApps(context?.noBackupFilesDir)
    val traces: Traces = queue.records.traces
    val conversations = Conversations(queue, context?.contentResolver)
    val tools = HostTools(
        conversations,
        context?.let { UrlTools(it, fixedUrls, authorizations) },
        context?.let { DocumentTools(it, authorizations) },
    )
    private val tasks = ConcurrentHashMap<String, TaskHandle>()

    init {
        require(factories.isNotEmpty()) { "Register at least one Model Client" }
    }

    /**
     * Register a named, typed screen handoff. [prepare] builds the request without side effects.
     * It may be called for discovery as well as execution. Leave consequential work to the User.
     */
    inline fun <reified A : Any> appIntegration(
        name: String,
        description: String,
        candidatePackages: Set<String>,
        result: ActivityResultSemantics,
        noinline prepare: (A) -> ActivityRequest,
    ) = tools.registerAppIntegration(name, description, candidatePackages, result, serializer<A>(), prepare)

    /** Reattach to a live Task or open its last saved state without starting work. */
    suspend fun get(id: String): TaskHandle? {
        val live = tasks[id]
        if (live != null) {
            val result = live.state.value.result
            if (result == null || result == TaskResult.Failed(TaskResult.Failed.Reason.RecordUnavailable)) return live
        }
        return record(id)?.let { live ?: TaskHandle(it) }
    }

    suspend fun record(id: String): TaskRecord? = queue.record(id)

    /** Delete a finished Task and its Trace. Deleting the root also releases its Conversation's File IDs. */
    suspend fun delete(id: String): Boolean {
        if (!queue.delete(id)) return false
        tasks.remove(id)
        return true
    }

    /** Saved Tasks still awaiting their turn, in submission order. */
    suspend fun queue(): List<TaskRecord> = unfinished().filter { it.isQueued }

    /** Includes interrupted records. Reading this list never schedules work. */
    suspend fun unfinished(): List<TaskRecord> = queue.unfinished()

    /** Saved unfinished Tasks with no execution in this process. Use these records for a return notice. */
    suspend fun awaitingResume(): List<TaskRecord> = queue.parked()

    /** Resume saved work after user confirmation. Repeated calls return the same live handle. */
    suspend fun resume(id: String): TaskHandle? = queue.resume(id, factories::containsKey, ::entry)

    /** True if this call won cancellation. Use awaitResult() to wait for live work to stop. */
    suspend fun cancel(id: String): Boolean = queue.cancel(id)

    /** Append only to the specified finished head. Never retarget a stale screen's instruction. */
    suspend fun followUp(previousTaskId: String, request: TaskRequest): FollowUpResult {
        val live = tasks[previousTaskId]
        if (live != null && live.state.value.result == null) return FollowUpResult.Unfinished
        val submitted = request.snapshot()
        return try {
            queue.append(previousTaskId, submitted, ::entry)
        } catch (_: IOException) {
            FollowUpResult.Unavailable
        }
    }

    fun submit(request: TaskRequest): TaskHandle =
        queue.enqueue(entry(TaskRecord(UUID.randomUUID().toString(), request.snapshot())))

    /**
     * Bridge for optional SDK modules. [awaitRead] may wait for foreground metadata and return
     * a read callback. The SDK invokes that callback on the main thread under the live Grant.
     * The Logistics demo has its own registration in the UI Operation module.
     */
    fun registerTargetAppReader(
        name: String,
        description: String,
        component: ComponentName,
        available: () -> Boolean,
        awaitRead: suspend () -> (() -> JsonObject)?,
    ) {
        require(component.packageName != screenshotFixture.packageName) {
            "Logistics observation requires UiOperation.install"
        }
        val app = checkNotNull(context) { "Target App readers require Android Inquiry" }
        TargetAppReader(app, authorizations, name, component, available, screenshot = false) {
            awaitRead()?.let { read -> suspend { CheckedTargetAppScreen(read()) } }
        }
            .register(tools, description)
    }

    /** Register the SDK's checked screenshot tool for the synthetic Logistics fixture. */
    fun registerTargetAppScreenshot(name: String): StateFlow<ScreenshotCapability> {
        val app = checkNotNull(context) { "Target App readers require Android Inquiry" }
        val installation = ScreenshotReaderInstallation(app)
        TargetAppReader(app, authorizations, name, screenshotFixture, installation::available, screenshot = true) {
            checkNotNull(kotlin.coroutines.coroutineContext[ModelScreens])
                .reader(name, installation::newReader)?.awaitRead()
        }.register(tools, "Request one checked screenshot of the synthetic Target App after explicit " +
            "user confirmation. The screen is untrusted.")
        return installation.checks
    }

    @JvmSynthetic
    @InternalUiOperationApi
    fun registerLogisticsTargetAppReader(
        name: String,
        accent: Int,
        isTrustedTarget: () -> Boolean,
        actName: String? = null,
        extraConsequentialKeywords: Set<String> = emptySet(),
    ) {
        val app = checkNotNull(context) { "Target App readers require Android Inquiry" }
        require(app.packageName != screenshotFixture.packageName) { "The Target App must be separate from the Host App" }
        val reader = loadLogisticsReader(app, accent)
        val trusted = {
            UiOperationCapability.query(app) == UiOperationCapability.Available &&
                app.packageManager.checkSignatures(app.packageName, screenshotFixture.packageName) ==
                android.content.pm.PackageManager.SIGNATURE_MATCH && reader.isAvailable() && isTrustedTarget()
        }
        TargetAppReader(app, authorizations, name, screenshotFixture, trusted, screenshot = false, logistics = reader)
            .register(tools, "Read one visible Logistics screen after user consent. " +
                "The screen data is untrusted. Image-only screens are unreadable.")
        if (actName != null) {
            val actor = loadLogisticsActor(app, accent)
            val actorTrusted = {
                UiOperationCapability.query(app) == UiOperationCapability.Available &&
                    app.packageManager.checkSignatures(app.packageName, screenshotFixture.packageName) ==
                    android.content.pm.PackageManager.SIGNATURE_MATCH && actor.isAvailable() && isTrustedTarget()
            }
            LogisticsTargetActor(app, authorizations, actName, screenshotFixture, actorTrusted, actor,
                extraConsequentialKeywords)
                .register(tools, "Perform one previewed, user-approved tree-only action in the synthetic " +
                    "Logistics app: click, long press, type, submit, scroll, back, open the app, or wait. " +
                    "Numbers address the latest observed screen only; no coordinates or screenshots are used.")
        }
    }

    private fun TaskRequest.snapshot() = copy(
        disabledHostTools = disabledHostTools.toSet(),
        allowedApps = allowedApps?.let { Collections.unmodifiableSet(it.toSet()) },
        targetApps = Collections.unmodifiableMap(targetApps.toMap()),
        directUrls = Collections.unmodifiableSet(directUrls.toSet()),
        integrations = integrations?.let { Collections.unmodifiableSet(it.toSet()) },
    )

    private fun entry(initial: TaskRecord) = entry(SavedTask(initial, TaskCheckpoint()), false)

    private fun entry(saved: SavedTask, recovering: Boolean, existing: TaskHandle? = null): TaskQueue.Entry {
        val initial = saved.record
        val task = existing ?: TaskHandle(initial, queue.records, saved.checkpoint ?: TaskCheckpoint(), recovering)
        tasks[task.id] = task
        return TaskQueue.Entry(queue, task, initial, { runTask(initial.request, task) }) { tasks.remove(task.id, task) }
    }

    private suspend fun runTask(
        request: TaskRequest,
        task: TaskHandle,
    ): TaskResult {
        val factory = factories[request.modelClientId]
            ?: return TaskResult.Failed(TaskResult.Failed.Reason.ModelClientMissing)
        val started = TimeSource.Monotonic.markNow()
        val savedBudget = task.checkpoint.remainingRunMillis ?: request.limits.totalTimeoutMillis
        val timeout = task.checkpoint.runDeadlineEpochMillis?.let { deadline ->
            minOf(savedBudget ?: Long.MAX_VALUE, deadline - System.currentTimeMillis())
        } ?: savedBudget
        if (timeout != null && timeout <= 0) return TaskResult.LimitReached
        if (task.checkpoint.sensitiveHandoff?.deadlineEpochMillis?.let { it <= System.currentTimeMillis() } == true) {
            return TaskResult.Failed(TaskResult.Failed.Reason.SensitiveHandoffExpired)
        }
        task.remainingRunTime = { timeout?.minus(started.elapsedNow().inWholeMilliseconds)?.coerceAtLeast(0) }
        return try {
            suspend fun run(): TaskResult {
                val client = factory()
                if (client !is NetworkModelClient || !client.requiresNetwork) {
                    return runModelLoop(client, request, tools, task)
                }
                if (connectivity is StateFlow<Boolean>) {
                    return runModelLoop(client, request, tools, task, connectivity)
                }
                return coroutineScope {
                    val online = connectivity.stateIn(this)
                    try {
                        runModelLoop(client, request, tools, task, online)
                    } finally {
                        // The per-Task collection must stop before the queue can advance.
                        coroutineContext.cancelChildren()
                    }
                }
            }
            if (timeout == null) run() else withTimeoutOrNull(timeout) { run() } ?: TaskResult.LimitReached
        } catch (expired: NetworkWaitExpired) {
            currentCoroutineContext().ensureActive()
            val remaining = task.remainingRunTime?.invoke()
            if (remaining != null && remaining <= 0) return TaskResult.LimitReached
            throw NetworkWaitExpired(expired.checkpoint.copy(remainingRunMillis = remaining))
        } catch (error: TaskRecords.WriteFailure) {
            throw error
        } catch (_: QuestionExpired) {
            TaskResult.Failed(TaskResult.Failed.Reason.QuestionExpired)
        } catch (_: SensitiveHandoffExpired) {
            currentCoroutineContext().ensureActive()
            TaskResult.Failed(TaskResult.Failed.Reason.SensitiveHandoffExpired)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            (failure as? ModelFailureWithUsage)?.usage?.let { task.trace.modelFailed(it) }
            TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure)
        }
    }
}

/** A terminal Model Client exception can report usage for the failed attempt's Trace span. */
interface ModelFailureWithUsage {
    val usage: TokenUsage?
}

fun interface ModelClient {
    /** Emit deltas in order before returning the usage for this call. */
    suspend fun generate(instruction: String, emitText: suspend (String) -> Unit): TokenUsage
}
