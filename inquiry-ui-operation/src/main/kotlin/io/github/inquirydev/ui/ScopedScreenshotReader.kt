@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.pm.PackageManager
import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.InternalScreenCaptureApi
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.TargetAppScreenshotReader
import io.github.inquirydev.screenshotFixture
import kotlinx.coroutines.flow.MutableStateFlow

/** Loaded by core from the SDK class loader. The reader uses one SDK session per Task. */
internal class ScopedScreenshotReader private constructor(
    private val app: Context,
    private val checks: MutableStateFlow<ScreenshotCapability>,
) : TargetAppScreenshotReader {
    private var session: ScreenshotSession? = null

    @JvmSynthetic override fun available(): Boolean = observer() != null

    private fun observer() = ScreenObservationService.connected?.takeIf {
        screenshotCaptureCapability(app) == ScreenshotCapability.Ready &&
            app.packageName != screenshotFixture.packageName &&
            app.packageManager.checkSignatures(app.packageName, screenshotFixture.packageName) ==
            PackageManager.SIGNATURE_MATCH
    }

    @JvmSynthetic override suspend fun awaitRead(): (suspend () -> CheckedTargetAppScreen)? {
        return observer()?.awaitScreenshot(this)
    }

    @JvmSynthetic internal fun isCurrent(service: ScreenObservationService): Boolean = observer() === service

    @JvmSynthetic internal fun session(): ScreenshotSession? =
        session ?: newSession(checks)?.also { session = it }

    override fun close() {
        session?.close()
        session = null
    }
}

@JvmSynthetic
@InternalScreenCaptureApi
fun screenshotCaptureCapability(context: Context): ScreenshotCapability {
    val platform = ScreenshotCapability.query(context)
    if (platform != ScreenshotCapability.Ready) return platform
    val observer = ScreenObservationService.connected
    if (observer?.packageName != context.packageName) {
        return ScreenshotCapability.Unavailable("The screen reader is disconnected.")
    }
    val screenshot = AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT
    if (observer.serviceInfo?.capabilities?.and(screenshot) != screenshot) {
        return ScreenshotCapability.Unsupported("The service does not have screenshot capability.")
    }
    if (sessionConstructor == null) {
        return ScreenshotCapability.Unavailable("The bundled screenshot checker is unavailable.")
    }
    return ScreenshotCapability.Ready
}

// The tree-only SDK has no dependency on the optional OCR artifact. The factory is fixed here.
private val sessionConstructor by lazy {
    runCatching {
        Class.forName("io.github.inquirydev.ui.screenshot.CheckedCaptureSession", false,
            ScreenObservationService::class.java.classLoader)
            .asSubclass(ScreenshotSession::class.java)
            .getDeclaredConstructor(MutableStateFlow::class.java)
            .apply { isAccessible = true }
    }.getOrNull()
}

private fun newSession(checks: MutableStateFlow<ScreenshotCapability>): ScreenshotSession? =
    runCatching { sessionConstructor?.newInstance(checks) }.getOrNull()
