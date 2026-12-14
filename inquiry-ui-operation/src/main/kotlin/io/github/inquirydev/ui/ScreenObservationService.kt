@file:OptIn(
    io.github.inquirydev.InternalScreenCaptureApi::class,
    io.github.inquirydev.InternalUiOperationApi::class,
)

package io.github.inquirydev.ui

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.inquirydev.ApprovalScope
import io.github.inquirydev.LogisticsScreenChoice
import io.github.inquirydev.TargetAppReadConsent
import io.github.inquirydev.TargetAppReadInteraction
import io.github.inquirydev.UiOperationCapability
import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.LogisticsActionRequest
import io.github.inquirydev.ModelImage
import io.github.inquirydev.UiActionKind
import io.github.inquirydev.screenshotFixture
import java.util.concurrent.Executor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Android service entry point for the optional NON_PLAY module. */
class ScreenObservationService : AccessibilityService() {
    private var pending: PendingRead? = null
    private var overlayRead: OverlayRead? = null

    /** Model-visible snapshots keyed by owning Task; never a service-global address book. */
    private val modelSnapshots = ModelSnapshotStore()

    override fun onServiceConnected() {
        if (UiOperationCapability.query(this) == UiOperationCapability.Available) connected = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        overlayRead?.let {
            handleOverlayEvent(it, event)
            return
        }
        val request = pending ?: return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.eventTime < request.armedAt) return
        val source = event.packageName?.toString()
        val name = event.className?.toString()
        when {
            deviceLocked() -> request.signal.trySend(Transition.Protected("system_authentication"))
            source in systemPackages && name?.let(systemAuthentication::containsMatchIn) == true ->
                request.signal.trySend(Transition.Protected("system_authentication"))
            source == request.target.packageName && name == request.target.className && event.windowId >= 0 ->
                request.signal.trySend(Transition.Target(event.windowId))
        }
    }

    override fun onInterrupt() {
        // No model-visible snapshot survives an interrupt/disconnect: contents may have changed unseen.
        modelSnapshots.clear()
        pending?.signal?.close()
        overlayRead?.stop("overlay_unavailable")
    }

    override fun onUnbind(intent: Intent): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        onInterrupt()
        if (connected === this) connected = null
    }

    // During an explicitly armed read, subscribe to transition metadata for the target and
    // framework authentication only. Release the subscription before inspecting any nodes.
    internal suspend fun awaitRead(target: ComponentName): (() -> Observation)? =
        when (val transition = awaitTransition(target)) {
            is Transition.Protected -> { { Observation("waiting_for_user", transition.reason, target.packageName) } }
            is Transition.Target -> { { observe(target, transition.windowId) } }
            null -> null
        }

    @JvmSynthetic
    internal suspend fun awaitScreenshot(reader: ScopedScreenshotReader): (suspend () -> CheckedTargetAppScreen)? =
        when (val transition = awaitTransition(screenshotFixture, freshEvent = true)) {
            is Transition.Protected -> suspend {
                Observation("waiting_for_user", transition.reason, screenshotFixture.packageName).checked()
            }
            is Transition.Target -> suspend { checkScreenshot(transition.windowId, reader) }
            null -> null
        }

    private suspend fun awaitTransition(target: ComponentName, freshEvent: Boolean = false): Transition? =
        withContext(Dispatchers.Main.immediate) {
            if (connected !== this@ScreenObservationService || pending != null || overlayRead != null) return@withContext null
            val request = PendingRead(target, if (freshEvent) SystemClock.uptimeMillis() else 0L)
            pending = request
            try {
                if (!setTransitionEvents(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, target.packageName)) {
                    return@withContext null
                }
                if (deviceLocked()) Transition.Protected("system_authentication")
                else request.signal.receiveCatching().getOrNull()
            } finally {
                pending = null
                request.signal.close()
                if (connected === this@ScreenObservationService) setTransitionEvents(0, target.packageName)
            }
        }

    private suspend fun checkScreenshot(id: Int, reader: ScopedScreenshotReader): CheckedTargetAppScreen {
        if (Build.VERSION.SDK_INT < 34) return Observation("unavailable").checked()
        fun verify() = if (reader.isCurrent(this)) {
            observe(screenshotFixture, id, forScreenshot = true)
        } else Observation("unavailable")
        val read = verify()
        if (read.status != "observed") return read.checked()
        val session = reader.session() ?: return Observation("unavailable", "ocr_initialization_failed").checked()
        val source = TargetWindowScreenshot(read, ::verify) { captureWindow(id, read.markers) }
        return try {
            session.check(source)
        } finally {
            source.disarm()
        }
    }

    @android.annotation.TargetApi(34)
    private suspend fun captureWindow(id: Int, markers: List<ScreenMarker>): TargetWindowCapture {
        val bounds = try {
            withTargetWindow(id) { Rect().also(it::getBoundsInScreen) }
        } catch (_: ProtectedWindow) {
            return TargetWindowCapture.Failed("protected_window")
        } ?: return TargetWindowCapture.Failed("window_changed")
        val localMarkers = markers.map { marker ->
            ScreenMarker(marker.number, Rect(marker.bounds).apply { offset(-bounds.left, -bounds.top) })
        }
        return suspendCancellableCoroutine { continuation ->
            val requestedAt = SystemClock.uptimeMillis()
            try {
                takeScreenshotOfWindow(id, imageExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val image = screenshot.hardwareBuffer.use { buffer ->
                            if (!continuation.isActive || screenshot.timestamp < requestedAt ||
                                buffer.width != bounds.width() || buffer.height != bounds.height() ||
                                buffer.width.toLong() * buffer.height > 12_000_000
                            ) return@use null
                            try {
                                val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                    ?: return@use null
                                try {
                                    hardware.copy(Bitmap.Config.ARGB_8888, true)
                                } finally {
                                    hardware.recycle()
                                }
                            } catch (_: RuntimeException) {
                                null
                            } catch (_: OutOfMemoryError) {
                                null
                            }
                        }
                        if (image == null) {
                            continuation.resume(TargetWindowCapture.Failed("capture_failed"))
                        } else {
                            continuation.resume(TargetWindowCapture.Frame(image, localMarkers)) { _, frame, _ ->
                                (frame as TargetWindowCapture.Frame).bitmap.recycle()
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        val reason = when (errorCode) {
                            ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "protected_window"
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "capture_interval"
                            ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "window_changed"
                            else -> "capture_failed"
                        }
                        continuation.resume(TargetWindowCapture.Failed(reason))
                    }
                })
            } catch (_: RuntimeException) {
                continuation.resume(TargetWindowCapture.Failed("capture_failed"))
            }
        }
    }

    @JvmSynthetic
    internal suspend fun readWithOverlay(
        target: ComponentName,
        consent: TargetAppReadConsent,
        interaction: TargetAppReadInteraction,
        accent: Int,
        guardedRead: suspend (() -> JsonObject) -> JsonObject,
    ): JsonObject = withContext(Dispatchers.Main.immediate) {
        val request = OverlayRead(target, interaction.taskId)
        fun paused(reason: String): JsonObject {
            // A wait must never leave a stale model-visible snapshot addressable.
            modelSnapshots.invalidate(interaction.taskId)
            return Observation("waiting_for_user", reason, target.packageName).json()
        }
        fun noReply(): JsonObject {
            modelSnapshots.invalidate(interaction.taskId)
            return request.reason?.let(::paused) ?: Observation("rejected").json()
        }
        if (connected !== this@ScreenObservationService || pending != null || overlayRead != null) {
            return@withContext paused("overlay_unavailable")
        }
        overlayRead = request
        try {
            val info = serviceInfo ?: return@withContext paused("overlay_unavailable")
            // Watch transitions across apps, without inspecting event sources or text.
            serviceInfo = info.apply {
                eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                packageNames = null
            }
            val ready = interaction.awaitTarget {
                prepareOverlay(request, consent, accent)
            }
            if (!ready) return@withContext noReply()
            val overlay = checkNotNull(request.overlay)
            val granted = interaction.requireGrant({ canReply(request) }) {
                prompt<ApprovalScope>(request, overlay::grant)
            }
            if (!granted) return@withContext noReply()
            val answer = interaction.askScreenQuestion { question ->
                prompt<LogisticsScreenChoice>(request) { reply -> overlay.question(question, reply) }
            }
            if (!answer) return@withContext noReply()
            val approved = interaction.approveRead {
                prompt<Boolean>(request) { reply -> overlay.approval(reply) }
            }
            if (!approved) return@withContext noReply()
            guardedRead {
                when {
                    !sameWindow(request) -> paused(request.reason ?: "unexpected_window")
                    !panelVisible(request) -> paused("overlay_unavailable")
                    else -> observe(target, request.windowId, overlay).let {
                        when {
                            it.status == "observed" -> {
                                // Only a tree actually returned to the model becomes addressable.
                                modelSnapshots.record(interaction.taskId, it.entries)
                                it.json()
                            }
                            it.status == "unexpected_screen" -> {
                                modelSnapshots.invalidate(interaction.taskId)
                                paused("unexpected_window")
                            }
                            else -> {
                                modelSnapshots.invalidate(interaction.taskId)
                                it.json()
                            }
                        }
                    }
                }
            }
        } finally {
            overlayRead = null
            try {
                request.overlay?.close()
            } finally {
                if (connected === this@ScreenObservationService) setTransitionEvents(0, target.packageName)
            }
        }
    }

    @JvmSynthetic
    internal suspend fun actWithOverlay(
        target: ComponentName,
        consent: TargetAppReadConsent,
        interaction: TargetAppReadInteraction,
        accent: Int,
        action: LogisticsActionRequest,
        extraConsequentialKeywords: Set<String>,
        guardedAct: suspend (suspend () -> JsonObject) -> JsonObject,
    ): JsonObject = withContext(Dispatchers.Main.immediate) {
        val request = OverlayRead(target, interaction.taskId)
        var launched = false
        fun paused(reason: String): JsonObject = buildJsonObject {
            put("status", "waiting_for_user")
            put("reason", reason)
            put("app", target.packageName)
            put("executed", false)
            put("launched", launched)
            put("foreground", foregroundPackage() ?: "unknown")
            put("action", action.kind.name)
            action.number?.let { put("number", it) }
        }
        fun noReply(): JsonObject {
            // A denied/stopped overlay wait invalidates the snapshot; launched state is preserved.
            modelSnapshots.invalidate(interaction.taskId)
            return request.reason?.let(::paused)
                ?: buildJsonObject {
                    put("status", "rejected")
                    put("executed", false)
                    put("launched", launched)
                    put("foreground", foregroundPackage() ?: "unknown")
                    put("action", action.kind.name)
                }
        }
        fun result(
            status: String,
            accepted: Boolean? = null,
            changed: Boolean? = null,
            stable: Boolean? = null,
            tree: String? = null,
            reason: String? = null,
            executed: Boolean = false,
            preview: ActionPreview? = null,
        ): JsonObject = buildJsonObject {
            put("status", status)
            accepted?.let { put("accepted", it) }
            put("executed", executed)
            put("launched", launched)
            changed?.let { put("changed", it) }
            stable?.let { put("stable", it) }
            // Honest foreground: the real package when known, otherwise "unknown" — never guessed.
            put("foreground", foregroundPackage() ?: "unknown")
            put("action", action.kind.name)
            action.number?.let { put("number", it) }
            reason?.let { put("reason", it) }
            preview?.let { put("effects", buildJsonArray { it.effects.forEach { e -> add(kotlinx.serialization.json.JsonPrimitive(e)) } }) }
            tree?.let { put("tree", it) }
        }
        // Raw Observation.json() drops launched/executed/action; non-observed act paths must go
        // through here so an open_app launch is never lost (and never repeated) on handoff.
        fun nonObserved(observation: Observation, executed: Boolean = false, preview: ActionPreview? = null): JsonObject =
            if (observation.status == "waiting_for_user") {
                paused(observation.reason ?: observation.status)
            } else {
                result(observation.status, accepted = false, reason = observation.reason,
                    executed = executed, preview = preview)
            }
        if (connected !== this@ScreenObservationService || pending != null || overlayRead != null) {
            return@withContext paused("overlay_unavailable")
        }
        overlayRead = request
        try {
            val info = serviceInfo ?: return@withContext paused("overlay_unavailable")
            serviceInfo = info.apply {
                eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                packageNames = null
            }
            // open_app is launched only after the Host ScreenTakeover confirmation that precedes
            // this call; the overlay approval below never retroactively covers a launch, and a
            // paused result reports launched=true so the caller never relaunches on handoff.
            val ready = interaction.awaitTarget {
                if (action.kind == UiActionKind.OpenApp) launched = launchTarget(target)
                prepareOverlay(request, consent, accent)
            }
            if (!ready) return@withContext noReply()
            val overlay = checkNotNull(request.overlay)
            if (action.kind == UiActionKind.OpenApp && !launched) {
                // Nothing was launched or executed; never claim otherwise on this path.
                modelSnapshots.invalidate(interaction.taskId)
                return@withContext result("action_failed", accepted = false, executed = false, reason = "launch_failed")
            }
            val granted = interaction.requireGrant({ canReply(request) }) {
                prompt<ApprovalScope>(request, overlay::grant)
            }
            if (!granted) return@withContext noReply()
            if (!sameWindow(request)) {
                modelSnapshots.invalidate(interaction.taskId)
                return@withContext paused(request.reason ?: "unexpected_window")
            }
            if (!panelVisible(request)) {
                modelSnapshots.invalidate(interaction.taskId)
                return@withContext paused("overlay_unavailable")
            }
            val actionNumber = action.number
            val submitNumber = action.submitNumber
            val before = observe(target, request.windowId, overlay)
            if (before.status != "observed") {
                modelSnapshots.invalidate(interaction.taskId)
                return@withContext nonObserved(before)
            }
            val preview = ScreenActions.preview(before.entries, action, extraConsequentialKeywords)
                ?: return@withContext result("invalid_number", reason = "number_not_in_latest_tree")
            // Both addresses (target and submit) must be known in the current Task's fresh
            // model-visible snapshot and still match the fresh tree. A missing prior number,
            // another Task's snapshot, or approval from an earlier snapshot is never accepted.
            val addressedNumbers = listOfNotNull(actionNumber, submitNumber)
            if (addressedNumbers.isNotEmpty()) {
                val recorded = modelSnapshots.recorded(interaction.taskId)
                val missing = ScreenActions.missingNumbers(recorded, addressedNumbers)
                if (missing.isNotEmpty()) {
                    return@withContext result("invalid_number", reason = "number_not_in_model_snapshot")
                }
                val stale = ScreenActions.isWholeSnapshotStale(recorded, before.entries) ||
                    addressedNumbers.any { n ->
                        ScreenActions.isStale(recorded!!.first { it.number == n }, before.entries, n)
                    }
                if (stale) {
                    modelSnapshots.invalidate(interaction.taskId)
                    return@withContext result("stale_number", changed = true, reason = "screen_changed_reread", preview = preview)
                }
            }
            val approved = interaction.approveAction {
                prompt<Boolean>(request) { reply -> overlay.actionApproval(preview, reply) }
            }
            if (!approved) return@withContext noReply()
            guardedAct {
                // Cancellation is honoured between effects (never deferred across the whole
                // sequence); each individual system action below is a single synchronous call.
                run {
                    when {
                        !sameWindow(request) -> {
                            modelSnapshots.invalidate(interaction.taskId)
                            paused(request.reason ?: "unexpected_window")
                        }
                        !panelVisible(request) -> {
                            modelSnapshots.invalidate(interaction.taskId)
                            paused("overlay_unavailable")
                        }
                        else -> {
                            val pre = observe(target, request.windowId, overlay)
                            when {
                                pre.status != "observed" -> {
                                    modelSnapshots.invalidate(interaction.taskId)
                                    nonObserved(pre)
                                }
                                !currentCoroutineContext().isActive ->
                                    result("cancelled", accepted = false, executed = false, preview = preview)
                                ScreenActions.isWholeSnapshotStale(before.entries, pre.entries) -> {
                                    modelSnapshots.invalidate(interaction.taskId)
                                    result("stale_number", changed = true, reason = "screen_changed_reread", preview = preview)
                                }
                                addressedNumbers.isNotEmpty() &&
                                    ScreenActions.missingNumbers(modelSnapshots.recorded(interaction.taskId), addressedNumbers).isNotEmpty() ->
                                    result("stale_number", changed = true, reason = "screen_changed_reread", preview = preview)
                                preview.entry != null && actionNumber != null &&
                                    ScreenActions.isStale(preview.entry, pre.entries, actionNumber) ->
                                    result("stale_number", changed = pre.tree != before.tree, reason = "screen_changed_reread", preview = preview)
                                preview.submitEntry != null && submitNumber != null &&
                                    ScreenActions.isStale(preview.submitEntry, pre.entries, submitNumber) ->
                                    result("stale_number", changed = pre.tree != before.tree, reason = "screen_changed_reread", preview = preview)
                                else -> {
                                    request.executing = true
                                    try {
                                        val accepted = when (action.kind) {
                                            UiActionKind.Back -> performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                                            UiActionKind.OpenApp -> launched
                                            UiActionKind.Wait -> { delay(action.waitMillis ?: 1_000L); true }
                                            UiActionKind.Type -> {
                                                val typed = performOnTarget(target, request, actionNumber ?: -1, UiActionKind.Type, action.text)
                                                if (submitNumber == null) {
                                                    typed
                                                } else {
                                                    // Never submit after a failed or cancelled type, a changed
                                                    // screen, a different/sensitive target, or entered text
                                                    // that differs from the approved text. The old code
                                                    // combined the two booleans but still performed submit.
                                                    val mid = if (typed) observe(target, request.windowId, overlay) else null
                                                    val targetNow = mid?.entries?.firstOrNull { it.number == actionNumber }
                                                    val targetFresh = preview.entry != null && targetNow != null &&
                                                        ScreenActions.identityMatchesTypeTarget(preview.entry, targetNow)
                                                    val submitFresh = mid?.status == "observed" && preview.submitEntry != null &&
                                                        !ScreenActions.isStale(preview.submitEntry, mid.entries, submitNumber)
                                                    val entered = if (typed && mid?.status == "observed") {
                                                        readEnteredText(target, request, actionNumber ?: -1)
                                                    } else null
                                                    val maySubmit = ScreenActions.canSubmitAfterType(
                                                        typed = typed,
                                                        cancelled = !currentCoroutineContext().isActive,
                                                        targetFresh = targetFresh,
                                                        enteredText = entered,
                                                        expectedText = action.text,
                                                        submitFresh = submitFresh,
                                                    ) && request.reason == null && sameWindow(request)
                                                    if (!maySubmit) false else {
                                                        performOnTarget(target, request, submitNumber, UiActionKind.Click, null)
                                                    }
                                                }
                                            }
                                            else -> performOnTarget(target, request, actionNumber ?: -1, action.kind, null)
                                        }
                                        var latest = observe(target, request.windowId, overlay)
                                        var stable = false
                                        val deadline = SystemClock.uptimeMillis() + 3_000L
                                        var previousTree = latest.tree
                                        while (latest.status == "observed" && SystemClock.uptimeMillis() < deadline) {
                                            delay(200)
                                            val next = observe(target, request.windowId, overlay)
                                            latest = next
                                            if (next.tree != null && next.tree == previousTree) { stable = true; break }
                                            previousTree = next.tree
                                        }
                                        when {
                                            latest.status == "waiting_for_user" -> {
                                                // Failed/sensitive readback: no stale snapshot survives the wait.
                                                modelSnapshots.invalidate(interaction.taskId)
                                                result("waiting_for_user", accepted = accepted, executed = true,
                                                    reason = latest.reason, preview = preview)
                                            }
                                            latest.status != "observed" -> {
                                                modelSnapshots.invalidate(interaction.taskId)
                                                result("action_failed", accepted = accepted, changed = null,
                                                    stable = stable, reason = latest.status, executed = true, preview = preview)
                                            }
                                            else -> {
                                                // The returned tree is model-visible; it becomes the
                                                // only addressable snapshot for this Task.
                                                modelSnapshots.record(interaction.taskId, latest.entries)
                                                result(if (accepted) "acted" else "action_failed",
                                                    accepted = accepted, changed = latest.tree != before.tree,
                                                    stable = stable, tree = latest.tree, executed = true, preview = preview)
                                            }
                                        }
                                    } finally {
                                        request.executing = false
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            overlayRead = null
            try {
                request.overlay?.close()
            } finally {
                if (connected === this@ScreenObservationService) setTransitionEvents(0, target.packageName)
            }
        }
    }

    /**
     * One fresh, content-free safety check after an explicit handoff Continue: succeeds only
     * when the current target window observes cleanly. No tree or text is returned, the prior
     * model snapshot is dropped either way (the model must re-read), and a still-sensitive
     * screen reports safe=false so the caller stays in handoff. Never polls.
     */
    @JvmSynthetic
    internal suspend fun verifySafeAfterHandoff(
        target: ComponentName,
        interaction: TargetAppReadInteraction,
        guardedVerify: suspend (suspend () -> JsonObject) -> JsonObject,
    ): JsonObject = withContext(Dispatchers.Main.immediate) {
        fun outcome(status: String, reason: String?, safe: Boolean): JsonObject = buildJsonObject {
            put("status", status)
            reason?.let { put("reason", it) }
            put("safe", safe)
            put("executed", false)
            put("launched", false)
            put("foreground", foregroundPackage() ?: "unknown")
        }
        if (connected !== this@ScreenObservationService || pending != null || overlayRead != null) {
            modelSnapshots.invalidate(interaction.taskId)
            return@withContext outcome("waiting_for_user", "overlay_unavailable", false)
        }
        guardedVerify {
            val windowId = currentTargetWindowId(target)
            val observation = if (windowId < 0) Observation("unexpected_screen") else observe(target, windowId)
            modelSnapshots.invalidate(interaction.taskId)
            if (observation.status == "observed") {
                outcome("observed", null, true)
            } else {
                outcome(observation.status, observation.reason, false)
            }
        }
    }

    /** Id of the current application window belonging to [target], or -1 when none is current. */
    private fun currentTargetWindowId(target: ComponentName): Int = try {
        @Suppress("DEPRECATION")
        val windows = windowsOnAllDisplays[Display.DEFAULT_DISPLAY].orEmpty()
        try {
            windows.firstOrNull { window ->
                if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) {
                    false
                } else {
                    // Windows expose no package name; the root node's package identifies the app.
                    val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
                    val pkg = root?.packageName?.toString()
                    root?.recycle()
                    pkg == target.packageName
                }
            }?.id ?: -1
        } finally {
            windows.forEach { it.recycle() }
        }
    } catch (_: RuntimeException) {
        -1
    }

    /**
     * One fresh safe read of the current target window after an explicit handoff
     * Continue, for a launched-only effect. Uses the same guarded one-shot
     * observation as [verifySafeAfterHandoff] but returns the tree on success and
     * records it as the Task's addressable snapshot; a sensitive or unreadable
     * screen yields no tree and no snapshot. Never polls and never launches.
     */
    @JvmSynthetic
    internal suspend fun readSafeAfterHandoff(
        target: ComponentName,
        interaction: TargetAppReadInteraction,
        guardedRead: suspend (suspend () -> JsonObject) -> JsonObject,
    ): JsonObject = withContext(Dispatchers.Main.immediate) {
        fun outcome(status: String, reason: String?): JsonObject = buildJsonObject {
            put("status", status)
            reason?.let { put("reason", it) }
            put("executed", false)
            put("launched", false)
            put("foreground", foregroundPackage() ?: "unknown")
            put("tree", JsonPrimitive(null as String?))
        }
        if (connected !== this@ScreenObservationService || pending != null || overlayRead != null) {
            modelSnapshots.invalidate(interaction.taskId)
            return@withContext outcome("waiting_for_user", "overlay_unavailable")
        }
        guardedRead {
            val windowId = currentTargetWindowId(target)
            val observation = if (windowId < 0) Observation("unexpected_screen") else observe(target, windowId)
            if (observation.status == "observed") {
                // Only a tree actually returned to the model becomes addressable.
                modelSnapshots.record(interaction.taskId, observation.entries)
                observation.json()
            } else {
                modelSnapshots.invalidate(interaction.taskId)
                outcome(observation.status, observation.reason)
            }
        }
    }

    private fun launchTarget(target: ComponentName): Boolean = try {
        startActivity(Intent().setComponent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: RuntimeException) {
        false
    }

    private fun performOnTarget(
        target: ComponentName,
        request: OverlayRead,
        number: Int,
        kind: UiActionKind,
        text: String?,
    ): Boolean = try {
        withTargetWindow(request.windowId, request.overlay) { window ->
            val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
            if (root == null) false else AndroidNode(root, target.packageName, request.windowId).use { node ->
                VisibleScreen.perform(node, target.packageName,
                    packageManager.getApplicationInfo(target.packageName, 0).loadLabel(packageManager).toString(),
                    number, kind, text)
            }
        } ?: false
    } catch (_: RuntimeException) {
        false
    }

    private fun readEnteredText(target: ComponentName, request: OverlayRead, number: Int): String? = try {
        withTargetWindow(request.windowId, request.overlay) { window ->
            val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
            if (root == null) null else AndroidNode(root, target.packageName, request.windowId).use { node ->
                VisibleScreen.numberedText(node, number)
            }
        }
    } catch (_: RuntimeException) {
        null
    }

    @Suppress("DEPRECATION")
    private fun foregroundPackage(): String? = try {
        rootInActiveWindow?.packageName?.toString()
    } catch (_: RuntimeException) {
        null
    }

    private suspend fun prepareOverlay(request: OverlayRead, consent: TargetAppReadConsent, accent: Int): Boolean {
        if (deviceLocked()) request.stop("system_authentication")
        if (withTimeoutOrNull(30_000) { request.arrived.await() } != true) {
            request.stop("unexpected_window")
            return false
        }
        val bounds = targetBounds(request)
        if (bounds == null) {
            request.stop("unexpected_window")
            return false
        }
        request.bounds = bounds
        val manager = getSystemService(WindowManager::class.java)
        if (manager == null) {
            request.stop("overlay_unavailable")
            return false
        }
        val overlay = ConsentOverlay(this, manager, bounds, consent, accent) { request.stop("ui_operation_paused") }
        request.overlay = overlay
        overlay.preparing()
        val visible = overlay.show() && withTimeoutOrNull(1_500) {
            while (request.reason == null && !panelVisible(request)) delay(50)
            request.reason == null
        } == true
        if (!visible) request.stop("overlay_unavailable")
        return visible
    }

    private suspend fun <T : Any> prompt(request: OverlayRead, render: ((T?) -> Unit) -> Unit): T? {
        if (!canReply(request)) return null
        val owner = currentCoroutineContext().job
        val reply = CompletableDeferred<T?>()
        render { choice ->
            if (owner.isActive && !reply.isCompleted && canReply(request)) reply.complete(choice)
        }
        return select {
            request.stopped.onAwait { null }
            reply.onAwait { it.takeIf { canReply(request) } }
        }
    }

    private fun canReply(request: OverlayRead): Boolean {
        if (!sameWindow(request)) request.stop("unexpected_window")
        else if (!panelVisible(request)) request.stop("overlay_unavailable")
        return request.reason == null
    }

    private fun handleOverlayEvent(request: OverlayRead, event: AccessibilityEvent) {
        if (request.reason != null) return
        val source = event.packageName?.toString()
        val name = event.className?.toString()
        if (deviceLocked() || (source in systemPackages && name?.let(systemAuthentication::containsMatchIn) == true)) {
            request.stop("system_authentication")
            return
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> when {
                source == request.target.packageName && name == request.target.className && event.windowId >= 0 -> {
                    if (request.windowId == -1) {
                        request.windowId = event.windowId
                        request.arrived.complete(true)
                    } else if (request.windowId != event.windowId) request.stop("unexpected_window")
                }
                request.windowId == -1 && source == packageName -> Unit // Host is still in front.
                source == packageName && isOverlayWindow(request, event.windowId) -> Unit
                else -> request.stop("unexpected_window")
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                if (request.windowId >= 0 && targetBounds(request) == null) request.stop("unexpected_window")
                if (request.bounds != null && !sameWindow(request)) request.stop("unexpected_window")
                if (request.sawPanel && !panelVisible(request)) request.stop("overlay_unavailable")
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (!request.executing && request.overlay != null && event.windowId == request.windowId) {
                    modelSnapshots.invalidate(request.taskId)
                    request.stop("unexpected_window")
                }
            }
        }
    }

    private fun sameWindow(request: OverlayRead): Boolean =
        request.reason == null && request.bounds != null && targetBounds(request) == request.bounds

    private fun targetBounds(request: OverlayRead): Rect? = try {
        withTargetWindow(request.windowId, request.overlay) { window -> Rect().also(window::getBoundsInScreen) }
    } catch (protected: ProtectedWindow) {
        request.stop(protected.reason)
        null
    } catch (_: RuntimeException) {
        request.stop("overlay_unavailable")
        null
    }

    private fun panelVisible(request: OverlayRead): Boolean =
        (request.overlay?.isShowing == true && overlayWindowMatches(request) { overlay, window ->
            overlay.isPanel(window)
        }).also {
            if (it) request.sawPanel = true
        }

    private fun isOverlayWindow(request: OverlayRead, id: Int): Boolean =
        overlayWindowMatches(request) { overlay, window -> window.id == id && overlay.owns(window) }

    @Suppress("DEPRECATION")
    private fun overlayWindowMatches(
        request: OverlayRead,
        matches: (ConsentOverlay, AccessibilityWindowInfo) -> Boolean,
    ): Boolean {
        val overlay = request.overlay ?: return false
        return try {
            val displays = windowsOnAllDisplays
            try {
                displays[Display.DEFAULT_DISPLAY].orEmpty().any { matches(overlay, it) }
            } finally {
                for (index in 0 until displays.size()) displays.valueAt(index).forEach { it.recycle() }
            }
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun Observation.json() = Json.encodeToJsonElement(this).jsonObject

    private fun setTransitionEvents(types: Int, targetPackage: String): Boolean {
        val info = serviceInfo ?: return false
        serviceInfo = info.apply {
            eventTypes = types
            packageNames = if (types == 0) arrayOf(targetPackage) else (systemPackages + targetPackage).toTypedArray()
        }
        return true
    }

    private fun deviceLocked(): Boolean = getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false

    private fun observe(
        component: ComponentName,
        windowId: Int,
        overlay: ConsentOverlay? = null,
        forScreenshot: Boolean = false,
    ): Observation {
        val targetPackage = component.packageName
        return try {
            val result = withTargetWindow(windowId, overlay) { window ->
                val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
                if (root == null) {
                    Observation("waiting_for_user", "protected_window", targetPackage)
                } else AndroidNode(root, targetPackage, windowId).use {
                    val app = packageManager.getApplicationInfo(targetPackage, 0)
                    VisibleScreen.observe(it, targetPackage, app.loadLabel(packageManager).toString(), forScreenshot)
                }
            } ?: Observation("unexpected_screen")
            if (result.status != "observed") return result
            if (withTargetWindow(windowId, overlay) { true } == true) {
                result
            } else Observation("unexpected_screen")
        } catch (protected: ProtectedWindow) {
            Observation("waiting_for_user", protected.reason, targetPackage)
        } catch (_: RuntimeException) {
            Observation("unreadable")
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            Observation("unavailable")
        }
    }

    @Suppress("DEPRECATION")
    private fun <T> withTargetWindow(id: Int, overlay: ConsentOverlay? = null, block: (AccessibilityWindowInfo) -> T): T? {
        if (connected !== this || UiOperationCapability.query(this) != UiOperationCapability.Available) return null
        if (deviceLocked()) throw ProtectedWindow("system_authentication")
        val displays = windowsOnAllDisplays
        try {
            val windows = displays[Display.DEFAULT_DISPLAY] ?: return null
            val target = windows.singleOrNull { it.id == id && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val targetBounds = target?.let { Rect().also(it::getBoundsInScreen) }
            var obscured = false
            for (other in windows) {
                if (other.id == id || overlay?.owns(other) == true || (target != null && other.layer < target.layer)) continue
                val bounds = Rect().also(other::getBoundsInScreen)
                val overlaps = targetBounds?.let { Rect.intersects(bounds, it) } ?: other.isActive
                if (!overlaps) continue
                if (other.type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                    if (insideSystemBar(bounds)) continue
                    throw ProtectedWindow("protected_window")
                }
                obscured = true
            }
            if (obscured || target == null || targetBounds?.isEmpty != false ||
                (!target.isActive && windows.none { it.isActive && overlay?.isPanel(it) == true }) || !target.isFocused
            ) return null
            return block(target)
        } finally {
            for (index in 0 until displays.size()) displays.valueAt(index).forEach { it.recycle() }
        }
    }

    private fun insideSystemBar(window: Rect): Boolean {
        val display = getSystemService(WindowManager::class.java)?.maximumWindowMetrics ?: return false
        val frame = display.bounds
        val bars = display.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
        return frame.contains(window) && (
            window.right <= frame.left + bars.left ||
                window.bottom <= frame.top + bars.top ||
                window.left >= frame.right - bars.right ||
                window.top >= frame.bottom - bars.bottom
            )
    }

    private class PendingRead(val target: ComponentName, val armedAt: Long) {
        val signal = Channel<Transition>(1)
    }

    private class OverlayRead(val target: ComponentName, val taskId: String = "") {
        val arrived = CompletableDeferred<Boolean>()
        val stopped = CompletableDeferred<Unit>()
        var windowId = -1
        var bounds: Rect? = null
        var overlay: ConsentOverlay? = null
        var executing = false
        var sawPanel = false
        var reason: String? = null
            private set

        fun stop(reason: String) {
            if (this.reason != null) return
            this.reason = reason
            overlay?.close()
            arrived.complete(false)
            stopped.complete(Unit)
        }
    }

    private sealed interface Transition {
        data class Target(val windowId: Int) : Transition
        data class Protected(val reason: String) : Transition
    }

    private class ProtectedWindow(val reason: String) : RuntimeException()

    /** A bitmap can be acquired once, during the consented read under the current Grant. */
    private class TargetWindowScreenshot(
        private val read: Observation,
        private val verify: () -> Observation,
        private val take: suspend () -> TargetWindowCapture,
    ) : ScreenshotWindow {
        private var open = true
        private var captured = false

        override suspend fun capture(): TargetWindowCapture {
            if (!open || captured) return TargetWindowCapture.Failed("window_changed")
            captured = true
            return take()
        }

        override fun validate(): CheckedTargetAppScreen? {
            if (!open) return failed("window_changed")
            val current = verify()
            return when {
                current.status == "waiting_for_user" -> current.checked()
                current != read -> failed("window_changed")
                else -> null
            }
        }

        override fun sensitive(reason: String): CheckedTargetAppScreen =
            Observation("waiting_for_user", reason, read.app).checked()

        override fun failed(reason: String, allowTree: Boolean): CheckedTargetAppScreen =
            if (allowTree && !read.imageOnly) read.copy(reason = reason).checked()
            else Observation("unreadable", reason, read.app).checked()

        override fun checkedImage(image: ModelImage): CheckedTargetAppScreen =
            read.copy(status = "screenshot_observed").checked(image)

        fun disarm() { open = false }
    }

    internal companion object {
        @get:JvmSynthetic
        @Volatile var connected: ScreenObservationService? = null
            private set

        private val systemPackages = setOf("android", "com.android.systemui")
        private val systemAuthentication = Regex("biometric|keyguard|confirmdevicecredential", RegexOption.IGNORE_CASE)
        private val imageExecutor = Executor { Dispatchers.Default.dispatch(EmptyCoroutineContext, it) }
    }
}

private class AndroidNode(
    private val node: AccessibilityNodeInfo,
    private val targetPackage: String,
    private val window: Int,
) : VisibleNode {
    override val id get() = node.viewIdResourceName?.takeUnless { it == "android:id/content" }
    override val text get() = node.text?.toString()
    override val description get() = node.contentDescription?.toString()
    override val hint get() = node.hintText?.toString()
    @Suppress("DEPRECATION")
    override val state get() = node.stateDescription?.toString() ?: when {
        node.isChecked -> "checked"
        node.isCheckable -> "unchecked"
        node.isSelected -> "selected"
        else -> null
    }
    override val visible get() = node.isVisibleToUser
    // The bundled fixture's search field is the one editable node the actor may operate; its
    // contents are model-supplied and user-approved. Every other editable/password node stays protected.
    override val sensitive get() = node.isPassword ||
        (node.isEditable && !ScreenActions.isTrustedFixtureSearch(
            targetPackage, node.packageName?.toString(), node.viewIdResourceName)) ||
        (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)
    override val clickable get() = node.isClickable
    override val longClickable get() = node.isLongClickable
    override val editable get() = node.isEditable
    override val scrollable get() = node.isScrollable

    override fun perform(kind: UiActionKind, text: String?): Boolean = try {
        when (kind) {
            UiActionKind.Click -> node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            UiActionKind.LongClick -> node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
            UiActionKind.Type -> node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) })
            UiActionKind.ScrollForward -> node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            UiActionKind.ScrollBackward -> node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            else -> false
        }
    } catch (_: RuntimeException) {
        false
    }
    override val protectedWindow get() = node.extras.getBoolean(UiOperation.PROTECTED_WINDOW_EXTRA)
    override val unreadableScreen get() = node.extras.getBoolean(UiOperation.UNREADABLE_SCREEN_EXTRA)
    override val inTargetWindow get() = node.windowId == window && node.packageName?.toString() == targetPackage
    override val enabled get() = node.isEnabled
    override val type get() = when {
        node.isHeading -> "Heading"
        node.className?.toString() in roles -> roles.getValue(node.className.toString())
        node.isCheckable -> "Checkable control"
        node.isClickable -> "Control"
        container -> "Group"
        else -> "Text"
    }
    override val container get() = node.className?.toString() in containers && !node.isClickable && !node.isLongClickable
    override val childCount get() = node.childCount
    override val screenBounds get() = Rect().also(node::getBoundsInScreen)
    override fun child(index: Int): VisibleNode? {
        val child = if (Build.VERSION.SDK_INT >= 33) node.getChild(index, 0) else node.getChild(index)
        return child?.let { AndroidNode(it, targetPackage, window) }
    }

    @Suppress("DEPRECATION")
    override fun close() = node.recycle()

    private companion object {
        val roles = mapOf(
            "android.widget.Button" to "Button",
            "android.widget.ImageButton" to "Image button",
            "android.widget.ImageView" to "Image",
            "android.widget.CheckBox" to "Checkbox",
            "android.widget.RadioButton" to "Radio button",
            "android.widget.Switch" to "Switch",
            "android.widget.TextView" to "Text",
        )
        val containers = setOf("android.view.ViewGroup", "android.widget.FrameLayout", "android.widget.LinearLayout",
            "android.widget.ScrollView", "com.android.internal.policy.DecorView")
    }
}
