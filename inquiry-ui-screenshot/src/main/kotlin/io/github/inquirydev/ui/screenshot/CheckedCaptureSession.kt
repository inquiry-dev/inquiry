@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui.screenshot

import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.ui.ScreenshotSession
import io.github.inquirydev.ui.ScreenshotWindow
import io.github.inquirydev.ui.TargetWindowCapture
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resumeWithException
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal class CheckedCaptureSession(
    private val state: (ScreenshotCapability) -> Unit,
    private val open: suspend () -> TextChecks = {
        worker(dispose = TextChecks::close, block = BundledTextChecks::open)
    },
) : ScreenshotSession {
    // Used only by the fixed UI Operation loader.
    private constructor(state: MutableStateFlow<ScreenshotCapability>) : this(state = { state.value = it })

    private var readers: TextChecks? = null
    private var disabled: String? = null
    private var retried = false

    @JvmSynthetic
    override suspend fun check(window: ScreenshotWindow): CheckedTargetAppScreen {
        disabled?.let { return window.failed(it) }
        val deadline = TimeSource.Monotonic.markNow() + 8.seconds
        return try {
            withTimeoutOrNull<CheckedTargetAppScreen>(8.seconds) { capture(window) }
                ?.takeUnless { deadline.hasPassedNow() }
                ?: disable(window, "screenshot_timeout")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ModelsMissing) {
            disable(window, "ocr_models_missing")
        } catch (_: InitializationFailed) {
            disable(window, "ocr_initialization_failed")
        } catch (_: OutOfMemoryError) {
            window.failed("screenshot_memory")
        } catch (_: Exception) {
            window.failed("screenshot_check_failed")
        } finally {
            if (disabled == null) state(ScreenshotCapability.Ready)
        }
    }

    private suspend fun capture(window: ScreenshotWindow): CheckedTargetAppScreen {
        window.validate()?.let { return it }
        return when (val capture = window.capture()) {
            is TargetWindowCapture.Failed -> when (capture.reason) {
                "protected_window" -> window.sensitive("protected_window")
                "window_changed" -> window.validate() ?: window.failed("window_changed")
                else -> window.validate() ?: window.failed(capture.reason, allowTree = true)
            }
            is TargetWindowCapture.Frame -> CaptureFrame(capture.bitmap).use { frame ->
                window.validate()?.let { return it }
                val checks = readers ?: initialize().also { readers = it }
                window.validate()?.let { return it }
                when (val check = checks.inspect(frame)) {
                    is CheckResult.Sensitive -> window.sensitive(check.reason)
                    CheckResult.Uncertain -> window.failed("ocr_incomplete")
                    is CheckResult.Clear -> {
                        window.validate()?.let { return it }
                        val bitmap = frame.acquire()
                        val image = worker(skip = frame::release) {
                            try {
                                encodeNumberedFrame(bitmap, capture.markers)
                            } finally {
                                frame.release()
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        window.validate() ?: image?.let(window::checkedImage) ?: window.failed("screenshot_encoding")
                    }
                }
            }
        }
    }

    private suspend fun initialize(): TextChecks {
        state(ScreenshotCapability.Initializing)
        val checks = try {
            try {
                open()
            } catch (failure: TemporaryInitializationFailure) {
                if (retried) throw failure
                retried = true
                open()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (missing: ModelsMissing) {
            throw missing
        } catch (_: Exception) {
            throw InitializationFailed()
        } catch (_: OutOfMemoryError) {
            throw InitializationFailed()
        }
        state(ScreenshotCapability.Ready)
        return checks
    }

    private fun disable(window: ScreenshotWindow, reason: String): CheckedTargetAppScreen {
        disabled = reason
        val explanation = when (reason) {
            "ocr_models_missing" -> "The bundled screenshot recognition models are unavailable."
            "ocr_initialization_failed" -> "Screenshot recognition could not initialize."
            else -> "Screenshot processing exceeded eight seconds."
        }
        state(ScreenshotCapability.Unavailable(explanation))
        return window.failed(reason)
    }

    override fun close() {
        try {
            readers?.close()
        } finally {
            readers = null
            state(ScreenshotCapability.Ready)
        }
    }
}

private class InitializationFailed : RuntimeException()

/** Native setup and encoding may finish after cancellation. Cleanup stays with the worker. */
private suspend fun <T> worker(
    dispose: (T) -> Unit = {},
    skip: () -> Unit = {},
    block: () -> T,
): T =
    suspendCancellableCoroutine { continuation ->
        Dispatchers.Default.dispatch(EmptyCoroutineContext, Runnable {
            if (!continuation.isActive) {
                skip()
                return@Runnable
            }
            val result = try {
                block()
            } catch (failure: Throwable) {
                continuation.resumeWithException(failure)
                return@Runnable
            }
            continuation.resume(result) { _, value, _ -> dispose(value) }
        })
    }
