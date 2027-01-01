@file:OptIn(
    io.github.inquirydev.InternalScreenCaptureApi::class,
    io.github.inquirydev.InternalUiOperationApi::class,
)

package io.github.inquirydev.ui

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
        pending?.let { handleReadEvent(it, event) }
    }

    private fun handleReadEvent(request: PendingRead, event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || event.eventTime < request.armedAt) return
        val source = event.packageName?.toString()
        val name = event.className?.toString()
        val arrival = request.arrival
        when {
            deviceLocked() || source in systemPackages && name?.let(systemAuthentication::containsMatchIn) == true ->
                request.end("system_authentication")
            source == request.target.packageName && name == request.target.className && event.windowId >= 0 ->
                if (arrival == null) {
                    val target = Transition.Target(event.windowId, event.eventTime, request)
                    request.arrival = target
                    request.signal.trySend(target)
                } else if (arrival.windowId != event.windowId) request.end("unexpected_window")
            arrival != null && !request.settled && source in request.transitionPackages &&
                inFront(arrival.windowId) -> request.homeAnnouncedAt = SystemClock.uptimeMillis()
            // Before arrival the User is still on the way. Afterwards any other app ends the
            // read, even if the User comes straight back. As for an overlay read, only the
            // Target App's own package stays exempt: its starting window and dialogs.
            arrival != null && source != request.target.packageName && event.eventTime >= arrival.at ->
                request.end("unexpected_window")
        }
    }

    override fun onInterrupt() {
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
        // Like a restart: a disconnected service keeps no screen the model read.
        modelSnapshots.clear()
        if (connected === this) connected = null
    }

    // An explicitly armed read keeps one subscription from before arrival until its result. It
    // hears the window transitions of every app, so that leaving the Target App and coming back is
    // never missed, and it inspects no nodes before the guarded callback runs. The caller calls
    // [awaitRead] or [awaitScreenshot] in a coroutine that also runs the returned callback: the
    // subscription ends when the callback finishes, or with that coroutine if it never runs.
    internal suspend fun awaitRead(target: ComponentName): (() -> Observation)? =
        when (val transition = awaitTransition(target, currentCoroutineContext().job)) {
            is Transition.Protected -> { { Observation("waiting_for_user", transition.reason, target.packageName) } }
            is Transition.Target -> { { observeArrival(transition) } }
            null -> null
        }

    private fun observeArrival(arrival: Transition.Target): Observation {
        val request = arrival.request
        val target = request.target
        return try {
            request.ended?.let { Observation("waiting_for_user", it, target.packageName) }
                ?: if (pending === request) observe(target, arrival.windowId) else Observation("unavailable")
        } finally {
            release(request)
        }
    }

    @JvmSynthetic
    internal suspend fun awaitScreenshot(
        reader: ScopedScreenshotReader,
        check: suspend (Int, () -> String?) -> CheckedTargetAppScreen = { id, left -> checkScreenshot(id, reader, left) },
    ): (suspend () -> CheckedTargetAppScreen)? =
        when (val transition = awaitTransition(screenshotFixture, currentCoroutineContext().job, freshEvent = true)) {
            is Transition.Protected -> suspend {
                Observation("waiting_for_user", transition.reason, screenshotFixture.packageName).checked()
            }
            is Transition.Target -> suspend { whileStaying(transition, check) }
            null -> null
        }

    private suspend fun awaitTransition(target: ComponentName, reading: Job, freshEvent: Boolean = false): Transition? =
        withContext(Dispatchers.Main.immediate) {
            if (connected !== this@ScreenObservationService || pending != null || overlayRead != null) return@withContext null
            val request = PendingRead(target, if (freshEvent) SystemClock.uptimeMillis() else 0L,
                transitionPackages())
            pending = request
            // Covers refusal, cancellation and failure between arrival and the guarded callback.
            reading.invokeOnCompletion { release(request) }
            var arrived = false
            try {
                if (!watchEveryApp(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)) return@withContext null
                val first = if (deviceLocked()) Transition.Protected("system_authentication")
                else request.signal.receiveCatching().getOrNull()
                val transition = if (first is Transition.Target) settledArrival(request, first) else first
                arrived = transition is Transition.Target
                transition
            } finally {
                if (!arrived) release(request)
            }
        }

    /** Ends the subscription of [request]; does nothing once it has ended. */
    private fun release(request: PendingRead) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { release(request) }
            return
        }
        if (pending !== request) return
        pending = null
        request.signal.close()
        if (connected === this) stopTransitionEvents()
    }

    /**
     * The announced window is listed and focused only later. Wait for it as an overlay read
     * does; the read that follows still makes every check of its own.
     */
    private suspend fun settledArrival(request: PendingRead, arrival: Transition.Target): Transition {
        var protected: Transition.Protected? = null
        stillBounds({ protected == null && request.ended == null }, { request.homeAnnouncedAt }) {
            try {
                withTargetWindow(arrival.windowId) { window -> Rect().also(window::getBoundsInScreen) }.also {
                    if (it == null && request.homeAnnouncedAt != null) request.end("unexpected_window")
                }
            } catch (failure: ProtectedWindow) {
                protected = Transition.Protected(failure.reason)
                null
            } catch (_: RuntimeException) {
                null
            }
        }
        request.settled = true
        return request.ended?.let(Transition::Protected) ?: protected ?: arrival
    }

    /** Recognition can take seconds, so the subscription is kept until it is done. */
    private suspend fun whileStaying(
        arrival: Transition.Target,
        check: suspend (Int, () -> String?) -> CheckedTargetAppScreen,
    ): CheckedTargetAppScreen {
        val request = arrival.request
        fun left(reason: String) =
            Observation("waiting_for_user", reason, request.target.packageName).checked()
        try {
            request.ended?.let { return left(it) }
            val listening = withContext(Dispatchers.Main.immediate) { pending === request }
            if (!listening) return Observation("unavailable").checked()
            val screen = check(arrival.windowId) { request.ended }
            // Events already queued on the main thread are handled before the result leaves.
            return withContext(Dispatchers.Main) { request.ended?.let(::left) ?: screen }
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) { release(request) }
        }
    }

    private suspend fun checkScreenshot(
        id: Int,
        reader: ScopedScreenshotReader,
        left: () -> String?,
    ): CheckedTargetAppScreen {
        if (Build.VERSION.SDK_INT < 34) return Observation("unavailable").checked()
        fun verify() = left()?.let { Observation("waiting_for_user", it, screenshotFixture.packageName) }
            ?: if (reader.isCurrent(this)) {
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
        val request = OverlayRead(target, interaction.taskId, transitionPackages(), homePackage())
        fun paused(reason: String) = Observation("waiting_for_user", reason, target.packageName).json()
        fun noReply() = request.reason?.let(::paused) ?: Observation("rejected").json()
        if (connected !== this@ScreenObservationService || pending != null || overlayRead != null) {
            return@withContext paused("overlay_unavailable")
        }
        overlayRead = request
        try {
            if (!watchEveryApp(overlayEvents)) return@withContext paused("overlay_unavailable")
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
                            it.status == "unexpected_screen" -> paused("unexpected_window")
                            else -> it.json()
                        }
                    }
                }
            }
        } finally {
            overlayRead = null
            try {
                request.overlay?.close()
            } finally {
                if (connected === this@ScreenObservationService) stopTransitionEvents()
            }
        }
    }.alsoForgetOnHandoff(interaction.taskId)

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
        val request = OverlayRead(target, interaction.taskId, transitionPackages(), homePackage())
        var launched = false
        fun paused(reason: String): JsonObject = buildJsonObject {
            put("status", "waiting_for_user")
            put("reason", reason)
            put("app", target.packageName)
            put("executed", false)
            put("launched", launched)
            put("foreground", "unknown")
            put("action", action.kind.name)
            action.number?.let { put("number", it) }
        }
        fun noReply(): JsonObject {
            // A denied or stopped overlay wait still reports whether the app was launched.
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
            foreground: String? = null,
        ): JsonObject = buildJsonObject {
            put("status", status)
            accepted?.let { put("accepted", it) }
            put("executed", executed)
            put("launched", launched)
            changed?.let { put("changed", it) }
            stable?.let { put("stable", it) }
            // Honest foreground: the real package when known, otherwise "unknown" — never guessed.
            put("foreground", if (status == "waiting_for_user") "unknown" else foreground ?: foregroundPackage() ?: "unknown")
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
            if (!watchEveryApp(overlayEvents)) return@withContext paused("overlay_unavailable")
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
                return@withContext result("action_failed", accepted = false, executed = false, reason = "launch_failed")
            }
            val granted = interaction.requireGrant({ canReply(request) }) {
                prompt<ApprovalScope>(request, overlay::grant)
            }
            if (!granted) return@withContext noReply()
            if (!sameWindow(request)) return@withContext paused(request.reason ?: "unexpected_window")
            if (!panelVisible(request)) return@withContext paused("overlay_unavailable")
            val actionNumber = action.number
            val submitNumber = action.submitNumber
            val before = observe(target, request.windowId, overlay)
            if (before.status != "observed") return@withContext nonObserved(before)
            val preview = ScreenActions.preview(before.entries, action, extraConsequentialKeywords)
                ?: return@withContext result("invalid_number", reason = "number_not_in_latest_tree")
            // Both addresses (target and submit) must be known in the current Task's fresh
            // model-visible snapshot and still match the fresh tree. A missing prior number,
            // another Task's snapshot, or approval from an earlier snapshot is never accepted.
            val addressedNumbers = listOfNotNull(actionNumber, submitNumber)
            val recorded = modelSnapshots.recorded(interaction.taskId)
            // Back names no number, so the whole screen must still be the one the model last read.
            // With no recorded snapshot (before a first read, after a handoff or a restart) there is
            // nothing to compare, and the User approves Back against the live screen. The dispatch
            // check below compares with [before], so it also holds the screen to that snapshot.
            if (action.kind == UiActionKind.Back && recorded != null &&
                ScreenActions.isWholeSnapshotStale(recorded, before.entries)
            ) {
                return@withContext result("stale_number", changed = true, reason = "screen_changed_reread", preview = preview)
            }
            if (addressedNumbers.isNotEmpty()) {
                val missing = ScreenActions.missingNumbers(recorded, addressedNumbers)
                if (missing.isNotEmpty()) {
                    return@withContext result("invalid_number", reason = "number_not_in_model_snapshot")
                }
                val stale = ScreenActions.isWholeSnapshotStale(recorded, before.entries) ||
                    addressedNumbers.any { n ->
                        ScreenActions.isStale(recorded!!.first { it.number == n }, before.entries, n)
                    }
                if (stale) {
                    return@withContext result("stale_number", changed = true, reason = "screen_changed_reread", preview = preview)
                }
            }
            val approved = interaction.approveAction {
                prompt<Boolean>(request) { reply -> overlay.actionApproval(preview, reply) }
            }
            if (!approved) return@withContext noReply()
            guardedAct act@{
                val owner = currentCoroutineContext().job
                fun stale(executed: Boolean = false): JsonObject =
                    result("stale_number", changed = true, reason = "screen_changed_reread",
                        accepted = false, executed = executed, preview = preview)
                fun stopped(executed: Boolean, accepted: Boolean) =
                    result("waiting_for_user", reason = request.reason ?: "unexpected_window",
                        executed = executed, accepted = accepted)
                if (!canReply(request)) return@act stopped(false, false)
                request.executing = true
                try {
                    // The approved snapshot, the complete current tree and the actual receiver
                    // are checked together. Never look a number up again in a different root.
                    var accepted = false
                    var fresh = false
                    val operation = VisibleScreen.Operation(actionNumber, action.kind) { screen, node, _ ->
                        fresh = !ScreenActions.isWholeSnapshotStale(before.entries, screen.entries) &&
                            (addressedNumbers.isEmpty() || !ScreenActions.isWholeSnapshotStale(
                                modelSnapshots.recorded(interaction.taskId), screen.entries))
                        if (!fresh || !canReply(request) || !owner.isActive) return@Operation
                        accepted = when (action.kind) {
                            UiActionKind.Back -> {
                                val dispatchedAt = SystemClock.uptimeMillis()
                                val sent = performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                                if (sent) {
                                    request.back = DispatchedBack(dispatchedAt,
                                        fromFixtureHome = screen.entries.any { it.id == "fixture_browse" })
                                }
                                sent
                            }
                            UiActionKind.OpenApp -> launched
                            UiActionKind.Wait -> true
                            else -> node?.perform(action.kind, action.text) == true
                        }
                    }
                    val pre = observe(target, request.windowId, overlay, operation = operation)
                    if (pre.status != "observed") return@act nonObserved(pre)
                    if (request.reason != null) return@act stopped(false, false)
                    if (!fresh) return@act stale()
                    owner.ensureActive()
                    if (action.kind == UiActionKind.Wait && !request.waitForReadback(action.waitMillis ?: 1_000L)) {
                        return@act stopped(true, false)
                    }
                    if (accepted && action.kind == UiActionKind.Type && submitNumber != null) {
                        // The typed value may have changed. Check the exact raw text and the
                        // approved submit receiver in a single fresh, fully inspected tree.
                        accepted = false
                        var typed: String? = null
                        val submit = VisibleScreen.Operation(submitNumber, UiActionKind.Click, actionNumber) { screen, node, entered ->
                            val field = screen.entries.firstOrNull { it.number == actionNumber }
                            val targetFresh = preview.entry != null && field != null &&
                                ScreenActions.identityMatchesTypeTarget(preview.entry, field)
                            val submitFresh = !ScreenActions.isStale(preview.submitEntry, screen.entries, submitNumber)
                            typed = entered
                            fresh = targetFresh && submitFresh && before.entries.filterNot { it.number == actionNumber } ==
                                screen.entries.filterNot { it.number == actionNumber }
                            if (fresh && canReply(request) && ScreenActions.canSubmitAfterType(
                                    typed = true, cancelled = !owner.isActive, targetFresh = targetFresh,
                                    enteredText = entered, expectedText = action.text, submitFresh = submitFresh,
                                )) {
                                accepted = node?.perform(UiActionKind.Click, null) == true
                            }
                        }
                        var mid = observe(target, request.windowId, overlay, operation = submit)
                        // A field reports its new text only after this thread has yielded to Android's
                        // accessibility events. The click stays gated on the exact approved text.
                        val typedBy = SystemClock.uptimeMillis() + 2_000L
                        while (mid.status == "observed" && fresh && typed != action.text &&
                            SystemClock.uptimeMillis() < typedBy
                        ) {
                            if (!request.waitForReadback(200)) return@act stopped(true, false)
                            mid = observe(target, request.windowId, overlay, operation = submit)
                        }
                        if (mid.status != "observed") {
                            return@act result(mid.status, reason = mid.reason, executed = true, accepted = false)
                        }
                        if (request.reason != null) return@act stopped(true, false)
                        if (!fresh) return@act stale(executed = true)
                        owner.ensureActive()
                    }
                    var latest = observe(target, request.windowId, overlay)
                    var stable = false
                    val deadline = SystemClock.uptimeMillis() + 3_000L
                    var previousTree = latest.tree
                    // After Back the Target App window can be gone before Android says what follows it.
                    // A closing Target App can also stay listed without content, which otherwise counts as
                    // a protected window. Back from its home screen only closes it, so wait there before
                    // asking the User.
                    val back = request.back
                    fun isLost(seen: Observation) = back != null && (seen.status == "unexpected_screen" ||
                        back.fromFixtureHome && seen.withoutContent)
                    var lost = isLost(latest)
                    while ((latest.status == "observed" || lost) && SystemClock.uptimeMillis() < deadline) {
                        if (!request.waitForReadback(200)) return@act stopped(true, accepted)
                        // Leaving for Home or returning to the Host ends this action. Neither tree
                        // is read.
                        if (back?.landedHome == true) {
                            return@act result(if (accepted) "acted" else "action_failed", accepted = accepted,
                                executed = true, changed = true, foreground = "unknown", preview = preview)
                        }
                        // Verify focus again using window metadata only.
                        back?.windowId?.let { id ->
                            if (targetBounds(request, id) == null) return@act stopped(true, accepted)
                            // The new window is not identified until Android announces it.
                            if (!back.hostConfirmed) return@let
                            if (!panelVisible(request)) {
                                request.stop("overlay_unavailable")
                                return@act stopped(true, accepted)
                            }
                            return@act result("acted", accepted = true, executed = true, changed = true,
                                foreground = packageName, preview = preview)
                        }
                        if (back?.windowId != null) continue
                        val next = observe(target, request.windowId, overlay)
                        lost = isLost(next)
                        latest = next
                        // A tree read just after Back can still be the screen that is leaving.
                        if (next.tree != null && next.tree == previousTree &&
                            (back == null || SystemClock.uptimeMillis() - back.dispatchedAt >= 1_000)
                        ) { stable = true; break }
                        previousTree = next.tree
                    }
                    // A new window that Android never identified is not a known destination.
                    if (back?.windowId != null || lost && latest.status == "unexpected_screen") {
                        request.stop("unexpected_window")
                        return@act stopped(true, accepted)
                    }
                    when {
                        latest.status == "waiting_for_user" ->
                            result("waiting_for_user", accepted = accepted, executed = true,
                                reason = latest.reason)
                        latest.status != "observed" ->
                            result("action_failed", accepted = accepted, changed = null,
                                stable = stable, reason = latest.status, executed = true, preview = preview)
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
        } finally {
            overlayRead = null
            try {
                request.overlay?.close()
            } finally {
                if (connected === this@ScreenObservationService) stopTransitionEvents()
            }
        }
    }.alsoForgetOnHandoff(interaction.taskId)

    /**
     * The outcome of an overlay read or action forgets the screen the model last read only when it
     * hands over to the User. Every other outcome (a refusal, an action that ran but could not
     * be read back, Back to Home or the Host) keeps it, so that Back is never approved as if the
     * model had read nothing. A kept snapshot authorizes nothing by itself: numbered actions and
     * Back still require the whole live tree to equal it, and the next read replaces it.
     */
    private fun JsonObject.alsoForgetOnHandoff(taskId: String): JsonObject = also {
        if ((it["status"] as? JsonPrimitive)?.content == "waiting_for_user") modelSnapshots.invalidate(taskId)
    }

    /**
     * One content-free safety check after an explicit handoff Continue. Continue is tapped in
     * the Host App, so the User first has to bring the Target App to the front, by the arrival
     * and settling rules of a read. Succeeds only when that window observes cleanly. No tree or
     * text is returned (Continue never authorizes sending tree data, which requires a separate
     * fresh one-read approval), and the prior model snapshot is dropped either way. A reason is
     * reported only for a sensitive or protected screen, so that not arriving never replaces
     * the category the handoff was opened for.
     */
    @JvmSynthetic
    internal suspend fun verifySafeAfterHandoff(
        target: ComponentName,
        interaction: TargetAppReadInteraction,
        guardedVerify: suspend (suspend () -> JsonObject) -> JsonObject,
    ): JsonObject = withContext(Dispatchers.Main.immediate) {
        val request = OverlayRead(target, interaction.taskId, transitionPackages(), homePackage())
        fun outcome(status: String, reason: String?, safe: Boolean): JsonObject = buildJsonObject {
            put("status", status)
            reason?.let { put("reason", it) }
            put("safe", safe)
            put("executed", false)
            put("launched", false)
            put("foreground", "unknown")
        }
        fun notChecked() = outcome("waiting_for_user",
            request.reason?.takeIf { it == "system_authentication" || it == "protected_window" }, false)
        modelSnapshots.invalidate(interaction.taskId)
        if (connected !== this@ScreenObservationService || pending != null || overlayRead != null) {
            return@withContext notChecked()
        }
        overlayRead = request
        try {
            if (!watchEveryApp(overlayEvents)) return@withContext notChecked()
            val arrived = interaction.awaitTarget {
                awaitArrival(request) && settledTargetBounds(request)?.also {
                    request.bounds = it
                    request.settled = true
                } != null
            }
            // The Grant and identity checks of guardedVerify run whether or not the User arrived.
            guardedVerify {
                if (!arrived || !sameWindow(request)) notChecked()
                else observe(target, request.windowId).let {
                    when (it.status) {
                        "observed" -> outcome("observed", null, true)
                        "waiting_for_user" -> outcome(it.status, it.reason, false)
                        else -> notChecked()
                    }
                }
            }
        } finally {
            overlayRead = null
            if (connected === this@ScreenObservationService) stopTransitionEvents()
        }
    }

    /** Watch [eventTypes] across apps, without inspecting event sources or text. */
    private fun watchEveryApp(eventTypes: Int): Boolean {
        val info = serviceInfo ?: return false
        serviceInfo = info.apply {
            this.eventTypes = eventTypes
            packageNames = null
        }
        return true
    }

    private fun homePackage(): String? = packageManager
        .resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
        ?.activityInfo?.packageName?.takeUnless { it == "android" }

    private fun launchTarget(target: ComponentName): Boolean = try {
        startActivity(Intent().setComponent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: RuntimeException) {
        false
    }


    @Suppress("DEPRECATION")
    private fun foregroundPackage(): String? = try {
        rootInActiveWindow?.packageName?.toString()
    } catch (_: RuntimeException) {
        null
    }

    /** The User has 30 seconds to bring the Target App to the front. Nothing is inspected before. */
    private suspend fun awaitArrival(request: OverlayRead): Boolean {
        if (deviceLocked()) request.stop("system_authentication")
        if (withTimeoutOrNull(30_000) { request.arrived.await() } == true) return true
        request.stop("unexpected_window")
        return false
    }

    private suspend fun prepareOverlay(request: OverlayRead, consent: TargetAppReadConsent, accent: Int): Boolean {
        if (!awaitArrival(request)) return false
        val manager = getSystemService(WindowManager::class.java)
        // An opening window can rest part-way and then move on. Until the panel is listed nothing
        // has been asked or read, so it is taken down and placed again where the window stops.
        repeat(3) {
            val bounds = settledTargetBounds(request)
            if (bounds == null) {
                request.stop("unexpected_window")
                return false
            }
            request.bounds = bounds
            if (manager == null) {
                request.stop("overlay_unavailable")
                return false
            }
            val overlay = ConsentOverlay(this, manager, bounds, consent, accent) { request.stop("ui_operation_paused") }
            request.overlay = overlay
            overlay.preparing()
            var moved = false
            // A slow device can take seconds to list a window it has been given. Nothing is asked
            // and nothing is read until the panel is listed; Stop and Cancel still end the wait.
            val listed = overlay.show() && withTimeoutOrNull(10_000) {
                while (request.reason == null) {
                    val visible = panelVisible(request)
                    val now = targetBounds(request)
                    moved = now != null && now != bounds
                    if (moved || visible) break
                    delay(50)
                }
                request.reason == null
            } == true
            if (listed && !moved) {
                request.settled = true
                return true
            }
            if (!listed) {
                request.stop("overlay_unavailable")
                return false
            }
            request.retired = overlay
            request.overlay = null
            request.bounds = null
            request.sawPanel = false
            overlay.close()
        }
        request.stop("unexpected_window")
        return false
    }

    /**
     * Android announces an activity when it resumes, before its window is listed, focused and
     * done moving. Only the announced window ID is waited for, and only for a short time.
     */
    private suspend fun settledTargetBounds(request: OverlayRead): Rect? =
        stillBounds({ request.reason == null }, { request.homeAnnouncedAt }) {
            targetBounds(request).also {
                if (it == null && request.homeAnnouncedAt != null) request.stop("unexpected_window")
            }
        }

    /** The bounds once they, and [homeAnnouncedAt], have not changed for half a second. */
    private suspend fun stillBounds(
        wanted: () -> Boolean,
        homeAnnouncedAt: () -> Long?,
        current: () -> Rect?,
    ): Rect? = withTimeoutOrNull(10_000) {
        var last: Rect? = null
        var stillSince = 0L
        while (wanted()) {
            val bounds = current()
            val now = SystemClock.uptimeMillis()
            if (bounds == null || bounds != last) {
                last = bounds
                stillSince = now
            } else if (now - maxOf(stillSince, homeAnnouncedAt() ?: 0L) >= 500) {
                return@withTimeoutOrNull bounds
            }
            delay(50)
        }
        null
    }

    /**
     * Packages a User passes through on the way to the Target App: Home, and system Recents and
     * the notification shade. Only their event package is compared; nothing of theirs is read.
     */
    private fun transitionPackages(): Set<String> {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        // System Recents can belong to a preinstalled Home app the User has replaced. Negative
        // priority marks framework fallbacks such as the one in Settings.
        val preinstalled = packageManager.queryIntentActivities(home, 0).filter {
            it.priority >= 0 && it.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0
        }
        val current = packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
        val homes = (preinstalled + listOfNotNull(current)).map { it.activityInfo.packageName }
        return homes.toSet() - "android" + "com.android.systemui"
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
        val back = request.back
        if (back != null) {
            if (back.landedHome) return
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && source != null &&
                source == request.homePackage && event.eventTime >= back.dispatchedAt
            ) {
                back.landedHome = true
                return
            }
        }
        val hostState = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && source == packageName
        // Android can announce a new focused window before identifying its package. Hold
        // just its ID until the next readback. A window change alone never proves a return.
        if (back?.fromFixtureHome == true &&
            (hostState || event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) &&
            event.eventTime >= back.dispatchedAt && event.windowId >= 0 && event.windowId != request.windowId &&
            (back.windowId == null || back.windowId == event.windowId) && targetBounds(request, event.windowId) != null
        ) {
            back.windowId = event.windowId
            if (hostState) back.hostConfirmed = true
            if (!panelVisible(request)) request.stop("overlay_unavailable")
            return
        }
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> when {
                source == request.target.packageName && name == request.target.className && event.windowId >= 0 -> {
                    if (request.windowId == -1) {
                        request.windowId = event.windowId
                        request.arrived.complete(true)
                    } else if (request.windowId != event.windowId || back?.windowId != null) request.stop("unexpected_window")
                }
                // Still on the way: the Host, Home or Recents.
                request.windowId == -1 && (source == packageName || source in request.transitionPackages) -> Unit
                // The target's starting window can be announced before or after its activity.
                // Until the target has settled, only the arrived window becoming focused decides.
                !request.settled && source == request.target.packageName -> Unit
                !request.settled && source in request.transitionPackages && targetBounds(request) != null ->
                    request.homeAnnouncedAt = SystemClock.uptimeMillis()
                // A panel that was taken down to be placed again can be announced late.
                !request.settled && source == packageName && request.retired?.announces(name) == true -> Unit
                source == packageName && isOwnOverlayEvent(request, name, event.windowId) -> Unit
                else -> request.stop("unexpected_window")
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val id = back?.windowId ?: request.windowId
                // An arriving window that has no settled bounds yet is waited for, not judged.
                if (request.bounds != null && id >= 0 && targetBounds(request, id) == null && back == null) {
                    request.stop("unexpected_window")
                }
                // After Back, the readback waits for Android to name what took the window's place.
                if (back == null && request.settled && !sameWindow(request)) request.stop("unexpected_window")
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

    private fun inFront(windowId: Int): Boolean = try {
        withTargetWindow(windowId) { true } == true
    } catch (_: RuntimeException) {
        false
    }

    private fun targetBounds(request: OverlayRead, id: Int = request.windowId): Rect? = try {
        withTargetWindow(id, request.overlay) { window -> Rect().also(window::getBoundsInScreen) }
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

    /**
     * Android can announce an overlay window before listing it. Such an event passes only while
     * the target is still the focused, unobscured window; any other listed window does not.
     */
    private fun isOwnOverlayEvent(request: OverlayRead, className: String?, id: Int): Boolean =
        overlayWindowMatches(request) { overlay, window -> window.id == id && overlay.owns(window) } ||
            request.overlay?.announces(className) == true &&
            !overlayWindowMatches(request) { _, window -> window.id == id } && sameWindow(request)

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

    /**
     * Without event types the service hears nothing. It never names a package here: Android 11
     * adds names to its filter but never removes them, so later reads would miss every other app.
     */
    private fun stopTransitionEvents() {
        val info = serviceInfo ?: return
        serviceInfo = info.apply { eventTypes = 0 }
    }

    private fun deviceLocked(): Boolean = getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false

    private fun observe(
        component: ComponentName,
        windowId: Int,
        overlay: ConsentOverlay? = null,
        forScreenshot: Boolean = false,
        operation: VisibleScreen.Operation? = null,
    ): Observation {
        val targetPackage = component.packageName
        return try {
            val result = withTargetWindow(windowId, overlay) { window ->
                val root = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
                if (root == null) {
                    Observation("waiting_for_user", "protected_window", targetPackage, withoutContent = true)
                } else AndroidNode(root, targetPackage, windowId).use {
                    val app = packageManager.getApplicationInfo(targetPackage, 0)
                    VisibleScreen.observe(it, targetPackage, app.loadLabel(packageManager).toString(), forScreenshot, operation)
                }
            } ?: Observation("unexpected_screen")
            // An operation rechecks the window and overlay immediately before dispatch.
            // A successful effect can itself change the window.
            if (operation != null || result.status != "observed") return result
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

    private class PendingRead(val target: ComponentName, val armedAt: Long, val transitionPackages: Set<String>) {
        val signal = Channel<Transition>(1)
        var arrival: Transition.Target? = null
        var settled = false

        /** See [OverlayRead.homeAnnouncedAt]. */
        var homeAnnouncedAt: Long? = null

        /** The first reason this read may no longer release anything. */
        @Volatile var ended: String? = null
            private set

        fun end(reason: String) {
            if (ended != null) return
            ended = reason
            signal.trySend(Transition.Protected(reason))
        }
    }

    private class DispatchedBack(val dispatchedAt: Long, val fromFixtureHome: Boolean) {
        var windowId: Int? = null
        var hostConfirmed = false
        var landedHome = false
    }

    private class OverlayRead(
        val target: ComponentName,
        val taskId: String,
        val transitionPackages: Set<String>,
        val homePackage: String?,
    ) {
        val arrived = CompletableDeferred<Boolean>()
        val stopped = CompletableDeferred<Unit>()
        var windowId = -1
        var bounds: Rect? = null
        var overlay: ConsentOverlay? = null
        var executing = false
        var back: DispatchedBack? = null
        var sawPanel = false

        /** The arrived window has stopped moving and, where there is an overlay, the panel is listed. */
        var settled = false

        /**
         * When one of [transitionPackages] was announced although the arrived Target App was in front
         * and still settling. Recents on Android 11 does that when its closing animation ends, after
         * the User has moved on. Leaving looks the same for an instant, so the Target App has to
         * settle again from here, and losing its window now ends this.
         */
        var homeAnnouncedAt: Long? = null
        var retired: ConsentOverlay? = null
        var reason: String? = null
            private set

        /** Stop ends either delay immediately. The next observation still verifies the target window. */
        suspend fun waitForReadback(millis: Long): Boolean {
            withTimeoutOrNull(millis) { stopped.await() }
            if (overlay?.isShowing != true) stop("overlay_unavailable")
            return reason == null
        }

        fun stop(reason: String) {
            if (this.reason != null) return
            this.reason = reason
            overlay?.close()
            arrived.complete(false)
            stopped.complete(Unit)
        }
    }

    private sealed interface Transition {
        class Target(val windowId: Int, val at: Long, val request: PendingRead) : Transition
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
        private const val overlayEvents = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOWS_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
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
