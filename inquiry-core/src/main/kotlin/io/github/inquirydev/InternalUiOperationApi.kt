@file:OptIn(io.github.inquirydev.InternalUiOperationApi::class)

package io.github.inquirydev

import android.content.Context
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put

/** Binary protocol between Inquiry artifacts. Applications use the UI Operation installation API. */
@RequiresOptIn
@Retention(AnnotationRetention.BINARY)
annotation class InternalUiOperationApi

/** SDK-verified request details and the separately attributed model explanation. */
@InternalUiOperationApi
class TargetAppReadConsent internal constructor(
    val host: String,
    val target: String,
    val packageName: String,
    val instruction: String,
    val explanation: String?,
)

/** Task waits used by the SDK's foreground Logistics presenter. */
@InternalUiOperationApi
class TargetAppReadInteraction internal constructor(
    private val call: HostUiCall,
    private val authorizations: Authorizations,
    private val target: UrlCandidate,
    private val name: String,
    private val targetIsCurrent: () -> Boolean,
) {
    /** Current Task identity, so screen snapshots are addressable only within their owning Task. */
    @get:JvmSynthetic
    val taskId: String get() = call.task.id

    /** Whether this call has found or been given a Target App Grant. */
    internal var grantHeld = false
        private set

    /**
     * Whether the User refused, or let time out, a prompt since the last [requireGrant]. A Stop
     * also leaves a prompt unanswered, but its result is a pause, never a rejection.
     */
    internal var declined = false
        private set

    @JvmSynthetic
    suspend fun awaitTarget(wait: suspend () -> Boolean): Boolean =
        call.waitForUser(HostUiKind.UiOperationConsent) { wait() }

    @JvmSynthetic
    suspend fun requireGrant(
        presentationIsCurrent: () -> Boolean,
        present: suspend (HostUiRequest) -> ApprovalScope?,
    ): Boolean {
        declined = false
        if (!targetIsCurrent() || !presentationIsCurrent()) return false
        if (authorizations.allowsTargetApp(target, call.task.id)) {
            grantHeld = true
            return true
        }
        val scope = awaitApproval(HostUiKind.UiOperationGrant, present) ?: return decline()
        if (!targetIsCurrent() || !presentationIsCurrent()) return false
        authorizations.rememberTargetApp(target, scope, call.task.id, name)
        grantHeld = true
        return true
    }

    @JvmSynthetic
    suspend fun askScreenQuestion(present: suspend (UserQuestion) -> LogisticsScreenChoice?): Boolean {
        val answered = call.waitForUser(HostUiKind.UiOperationQuestion) {
            call.task.askOnTarget("Which Logistics screen are you checking?", call.callId) {
                present(it)?.label
            }.also { call.userAnswer = it } != null
        }
        return answered || decline()
    }

    @JvmSynthetic
    suspend fun approveRead(present: suspend (HostUiRequest) -> Boolean?): Boolean =
        awaitApproval(HostUiKind.UiOperationConsent, present) == true || decline()

    @JvmSynthetic
    suspend fun approveAction(present: suspend (HostUiRequest) -> Boolean?): Boolean =
        awaitApproval(HostUiKind.UiOperationConsent, present) == true || decline()

    // A target that changed meanwhile is the reason for the rejection, not the User.
    private fun decline(): Boolean {
        declined = targetIsCurrent()
        return false
    }

    private suspend fun <T : Any> awaitApproval(kind: HostUiKind, present: suspend (HostUiRequest) -> T?): T? =
        call.waitForUser(kind) { request ->
            withTimeoutOrNull(call.task.initial.request.approvalTimeoutMillis) { present(request) }
        }
}

@InternalUiOperationApi
enum class LogisticsScreenChoice(val label: String) {
    OrderDetails("Order details"), OrderList("Order list"), StatusImage("Status image"), Other("Other screen")
}

/** Tree-only actions the fixed synthetic Logistics actor may perform. No coordinates or screenshots. */
enum class UiActionKind { Click, LongClick, Type, ScrollForward, ScrollBackward, Back, OpenApp, Wait }

/** One requested Logistics action. [number] addresses the latest observed tree only. */
@InternalUiOperationApi
data class LogisticsActionRequest(
    val kind: UiActionKind,
    val number: Int? = null,
    val submitNumber: Int? = null,
    val text: String? = null,
    val waitMillis: Long? = null,
    val declaredConsequential: Boolean = false,
)

@InternalUiOperationApi
interface SdkLogisticsReader {
    @JvmSynthetic
    fun isAvailable(): Boolean

    @JvmSynthetic
    suspend fun read(
        consent: TargetAppReadConsent,
        interaction: TargetAppReadInteraction,
        guardedRead: suspend (() -> JsonObject) -> JsonObject,
    ): JsonObject

    /** Check the current window once, returning its safety status without a tree. */
    @JvmSynthetic
    suspend fun verifySafeAfterHandoff(
        consent: TargetAppReadConsent,
        interaction: TargetAppReadInteraction,
        guardedVerify: suspend (suspend () -> JsonObject) -> JsonObject,
    ): JsonObject
}

@InternalUiOperationApi
interface SdkLogisticsActor {
    @JvmSynthetic
    fun isAvailable(): Boolean

    @JvmSynthetic
    suspend fun act(
        consent: TargetAppReadConsent,
        interaction: TargetAppReadInteraction,
        request: LogisticsActionRequest,
        extraConsequentialKeywords: Set<String>,
        guardedAct: suspend (suspend () -> JsonObject) -> JsonObject,
    ): JsonObject

    /**
     * One fresh safety check after an explicit handoff Continue. Implementations report
     * `safe=true` only for a cleanly observed current target window and never return screen
     * content. The default (no SDK service) is never safe, so callers stay in handoff.
     */
    @JvmSynthetic
    suspend fun verifySafeAfterHandoff(
        consent: TargetAppReadConsent,
        interaction: TargetAppReadInteraction,
        guardedVerify: suspend (suspend () -> JsonObject) -> JsonObject,
    ): JsonObject = kotlinx.serialization.json.buildJsonObject {
        put("status", "unavailable")
        put("safe", false)
    }
}

// Only the fixed, packaged SDK implementation is eligible to present these waits.
@JvmSynthetic
internal fun loadLogisticsReader(context: Context, accent: Int): SdkLogisticsReader =
    Class.forName("io.github.inquirydev.ui.LogisticsReader", false, SdkLogisticsReader::class.java.classLoader)
        .asSubclass(SdkLogisticsReader::class.java)
        .getDeclaredConstructor(Context::class.java, Int::class.javaPrimitiveType)
        .apply { isAccessible = true }
        .newInstance(context, accent)

@JvmSynthetic
internal fun loadLogisticsActor(context: Context, accent: Int): SdkLogisticsActor =
    Class.forName("io.github.inquirydev.ui.LogisticsReader", false, SdkLogisticsActor::class.java.classLoader)
        .asSubclass(SdkLogisticsActor::class.java)
        .getDeclaredConstructor(Context::class.java, Int::class.javaPrimitiveType)
        .apply { isAccessible = true }
        .newInstance(context, accent)
