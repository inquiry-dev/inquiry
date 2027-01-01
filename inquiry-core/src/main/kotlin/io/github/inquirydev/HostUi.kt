package io.github.inquirydev

import android.app.Activity
import android.app.Dialog
import android.os.Looper
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

@Serializable
data class HostUiRequest(
    val id: String,
    val toolCallId: String,
    val kind: HostUiKind = HostUiKind.Foreground,
    /** Sensitive-handoff classification category only; never screen content. */
    val category: String? = null,
    /** Sensitive-handoff target app package only. */
    val targetPackage: String? = null,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(id: String, toolCallId: String, kind: HostUiKind = HostUiKind.Foreground) :
        this(id, toolCallId, kind, null, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(id: String, toolCallId: String) : this(id, toolCallId, HostUiKind.Foreground)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(id: String = this.id, toolCallId: String = this.toolCallId, kind: HostUiKind = this.kind) =
        HostUiRequest(id, toolCallId, kind, category, targetPackage)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(id: String = this.id, toolCallId: String = this.toolCallId) =
        HostUiRequest(id, toolCallId, kind, category, targetPackage)
}

enum class HostUiKind {
    Foreground, AppSelection, TargetAppGrant, ScreenTakeover, DataTransferApproval, FileSelection, SensitiveScreen,
    UiOperationConsent, UiOperationPaused, UiOperationGrant, UiOperationQuestion
}

/** Attach an eligible Activity in onResume and detach it before leaving onPause. */
class HostUi internal constructor() {
    internal class Screen(val activity: Activity)
    private val screen = MutableStateFlow<Screen?>(null)

    fun attach(activity: Activity) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (screen.value?.activity !== activity) screen.value = Screen(activity)
    }

    fun detach(activity: Activity) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val attached = screen.value
        if (attached?.activity === activity) screen.compareAndSet(attached, null)
    }

    internal fun current() = screen.value?.takeUnless { it.activity.isFinishing || it.activity.isDestroyed }

    internal suspend fun awaitScreen() {
        screen.first { current() != null }
    }

    internal suspend fun awaitDeparture(attached: Screen) {
        screen.first { it !== attached }
    }
}

internal class HostUiCall(val ui: HostUi, val task: TaskHandle, val callId: String) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<HostUiCall>
    val lock = Mutex()
    var userAnswer: UserAnswer? = null

    /**
     * Set by a screen operation when the User refused, or let time out, one of its prompts.
     * The result the model gets is unchanged; the Task answers the same call Rejected from then on.
     */
    var refused = false

    /**
     * Set only when this dispatch resumes a call parked in a sensitive handoff by a
     * dead process. Handlers must re-enter the handoff wait (and its fresh verification)
     * instead of executing the redacted pending action.
     */
    var sensitiveResume: SensitiveHandoffPending? = null
}

/**
 * From a registered Host Tool, wait for a resumed screen and use it on the main thread.
 * The callback must return promptly and must not retain the Activity.
 */
suspend fun <T> withHostUi(block: (Activity) -> T): T {
    val call = checkNotNull(currentCoroutineContext()[HostUiCall]) { "Requires a running Host Tool" }
    return call.lock.withLock {
        withContext(Dispatchers.Main.immediate) {
            val screen = call.awaitForeground()
            currentCoroutineContext().ensureActive()
            block(screen.activity)
        }
    }
}

private suspend fun HostUiCall.awaitForeground(notify: (() -> (() -> Unit))? = null): HostUi.Screen {
    var attached = ui.current()
    while (attached == null) {
        waitForUser(HostUiKind.Foreground) {
            val dismiss = if (ui.current() == null) notify?.invoke() else null
            try {
                ui.awaitScreen()
            } finally {
                dismiss?.invoke()
            }
        }
        // The Activity may have paused during the disk write.
        attached = ui.current()
    }
    return attached
}

internal suspend fun <T> HostUiCall.waitForUser(
    kind: HostUiKind,
    category: String? = null,
    targetPackage: String? = null,
    sensitiveHandoff: SensitiveHandoffPending? = null,
    block: suspend (HostUiRequest) -> T,
): T {
    val step = task.state.value.step
    val clock = checkNotNull(currentCoroutineContext()[ToolClock])
    val request = HostUiRequest(UUID.randomUUID().toString(), callId, kind, category, targetPackage)
    clock.pause()
    try {
        task.publish(TaskEvent.HostUiRequested(request, step), sensitiveHandoff = sensitiveHandoff)
        val reply = block(request)
        task.publish(TaskEvent.HostUiReturned(request, step))
        return reply
    } finally {
        clock.resume()
    }
}

internal class HostChoice<T>(val screen: HostUi.Screen, val value: T?)

/** Dismiss a departed screen's prompt and require a fresh choice after returning. */
internal suspend fun <T : Any> HostUiCall.targetPrompt(
    kind: HostUiKind,
    notify: () -> (() -> Unit),
    prompt: (Activity, (T?) -> Unit) -> Dialog,
): HostChoice<T> = lock.withLock {
    withContext(Dispatchers.Main.immediate) {
        var choice: HostChoice<T>? = null
        while (choice == null) {
            choice = promptOnScreen(awaitForeground(notify), kind, prompt)
        }
        choice
    }
}

/** An approval after Screen Takeover is valid only on the screen that confirmed the switch. */
internal suspend fun <T : Any> HostUiCall.targetPromptOn(
    screen: HostUi.Screen,
    kind: HostUiKind,
    prompt: (Activity, (T?) -> Unit) -> Dialog,
): HostChoice<T>? = lock.withLock {
    withContext(Dispatchers.Main.immediate) { promptOnScreen(screen, kind, prompt) }
}

/** The handoff deadline also bounds the wait for the User that follows an explicit Continue. */
internal suspend fun <T : Any> HostUiCall.withinHandoffDeadline(block: suspend () -> T): T {
    val deadline = task.checkpoint.sensitiveHandoff?.takeIf { it.toolCallId == callId }?.deadlineEpochMillis
        ?: return block()
    return withTimeoutOrNull(deadline - System.currentTimeMillis()) { block() }
        ?.takeIf { System.currentTimeMillis() < deadline } ?: throw SensitiveHandoffExpired()
}

/**
 * Wait for a Host screen again, showing [notify] while the User is elsewhere. The handoff is
 * still pending until then, so its deadline bounds this wait too.
 */
internal suspend fun HostUiCall.awaitReturn(notify: () -> (() -> Unit)) {
    withinHandoffDeadline {
        lock.withLock { withContext(Dispatchers.Main.immediate) { awaitForeground(notify) } }
    }
}

/** Keep the handoff pending while the User is in the Target App. */
internal suspend fun HostUiCall.screenHandoffPrompt(
    kind: HostUiKind,
    notify: (() -> (() -> Unit))?,
    category: String? = null,
    targetPackage: String? = null,
    executed: Boolean = false,
    launched: Boolean = false,
    accepted: Boolean? = null,
    resumeInHandoff: Boolean = true,
    grantHeld: Boolean? = null,
    prompt: (Activity, (Unit?) -> Unit) -> Dialog,
): HostChoice<Unit> = lock.withLock {
    withContext(Dispatchers.Main.immediate) {
        val existing = task.checkpoint.sensitiveHandoff?.takeIf { it.toolCallId == callId }
        val deadline = existing?.deadlineEpochMillis ?: task.initial.request.limits.sensitiveHandoffTimeoutMillis
            ?.takeIf { kind == HostUiKind.SensitiveScreen }
            ?.let { deadlineAfter(System.currentTimeMillis(), it) }
        val pending = if (category != null && targetPackage != null) {
            SensitiveHandoffPending(
                callId, category, targetPackage, executed, launched, accepted, resumeInHandoff, deadline,
                grantHeld,
            )
        } else null
        waitForUser(kind, category, targetPackage, pending) {
            suspend fun promptUntilAnswered(): HostChoice<Unit> {
                var choice: HostChoice<Unit>? = null
                while (choice == null) {
                    val dismiss = if (ui.current() == null) notify?.invoke() else null
                    try {
                        ui.awaitScreen()
                    } finally {
                        dismiss?.invoke()
                    }
                    val attached = ui.current() ?: continue
                    choice = showTargetPrompt(attached, prompt)
                }
                return choice
            }
            if (deadline == null) promptUntilAnswered() else {
                withTimeoutOrNull(deadline - System.currentTimeMillis()) { promptUntilAnswered() }
                    ?.takeIf { System.currentTimeMillis() < deadline } ?: throw SensitiveHandoffExpired()
            }
        }
    }
}

private suspend fun <T : Any> HostUiCall.promptOnScreen(
    attached: HostUi.Screen,
    kind: HostUiKind,
    prompt: (Activity, (T?) -> Unit) -> Dialog,
): HostChoice<T>? = waitForUser(kind) { showTargetPrompt(attached, prompt) }

private suspend fun <T : Any> HostUiCall.showTargetPrompt(
    attached: HostUi.Screen,
    prompt: (Activity, (T?) -> Unit) -> Dialog,
): HostChoice<T>? {
    if (ui.current() !== attached) return null
    return coroutineScope {
        val owner = currentCoroutineContext().job
        val answer = CompletableDeferred<HostChoice<T>>()
        val departure = async(start = CoroutineStart.UNDISPATCHED) { ui.awaitDeparture(attached) }
        val dialog = prompt(attached.activity) {
            if (owner.isActive && ui.current() === attached) answer.complete(HostChoice(attached, it))
        }
        try {
            dialog.show()
            select {
                answer.onAwait { it }
                departure.onAwait { null }
            }
        } finally {
            departure.cancel()
            dialog.dismiss()
        }
    }
}
