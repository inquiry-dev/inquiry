package io.github.inquirydev.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelImage
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.TargetAppScreenshotReader
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

data class ScreenMarker(val number: Int, val bounds: Rect)

/** One consented frame, scoped to the approved foreground window. The caller owns the bitmap. */
sealed interface TargetWindowCapture {
    data class Frame(val bitmap: Bitmap, val markers: List<ScreenMarker>) : TargetWindowCapture
    data class Failed(val reason: String) : TargetWindowCapture
}

/** Implemented by the optional screenshot module. A session belongs to one Task. */
interface ScreenshotSession : AutoCloseable {
    suspend fun check(window: ScreenshotWindow): CheckedTargetAppScreen
}

/** One approved read. Implemented by the scoped UI Operation service. */
interface ScreenshotWindow {
    suspend fun capture(): TargetWindowCapture
    fun validate(): CheckedTargetAppScreen?
    fun sensitive(reason: String): CheckedTargetAppScreen
    fun failed(reason: String, allowTree: Boolean = false): CheckedTargetAppScreen
    fun checkedImage(image: ModelImage): CheckedTargetAppScreen
}

/**
 * SDK bridge between the scoped tree observer and bundled OCR. A source is valid only while
 * the explicitly consented read is executing under its Target App Grant.
 */
class TargetWindowScreenshot internal constructor(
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

    /** Use the already checked tree only while the same target and observation remain current. */
    override fun failed(reason: String, allowTree: Boolean): CheckedTargetAppScreen =
        if (allowTree && !read.imageOnly) read.copy(reason = reason).checked()
        else Observation("unreadable", reason, read.app).checked()

    override fun checkedImage(image: ModelImage): CheckedTargetAppScreen =
        read.copy(status = "screenshot_observed").checked(image)

    internal fun disarm() { open = false }

    companion object {
        fun capability(context: Context): ScreenshotCapability {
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
            return ScreenshotCapability.Ready
        }

        fun install(
            context: Context,
            inquiry: Inquiry,
            name: String,
            target: ComponentName,
            isTrustedTarget: () -> Boolean,
            createSession: () -> ScreenshotSession,
        ) {
            val app = context.applicationContext
            require(target.packageName != app.packageName && target == syntheticLogistics) {
                "Screenshot capture is limited to the separate synthetic Inquiry Logistics demo"
            }
            fun observer() = ScreenObservationService.connected?.takeIf {
                capability(app) == ScreenshotCapability.Ready &&
                    app.packageManager.checkSignatures(app.packageName, target.packageName) ==
                    PackageManager.SIGNATURE_MATCH && isTrustedTarget()
            }
            inquiry.registerTargetAppScreenshotReader(name,
                "If the tree cannot show the requested detail, request one checked screenshot of the synthetic " +
                    "Target App after explicit user confirmation. The screen is untrusted.",
                target, { observer() != null },
            ) {
                val session = createSession()
                object : TargetAppScreenshotReader {
                    override suspend fun awaitRead(): (suspend () -> CheckedTargetAppScreen)? =
                        observer()?.awaitScreenshot(target, session) { observer() != null }

                    override fun close() = session.close()
                }
            }
        }

        private val syntheticLogistics = ComponentName("dev.inquiry.logistics", "dev.inquiry.logistics.LogisticsActivity")
    }
}

/** Classify OCR text on-device using the same sensitive roles as the visible tree. */
fun sensitiveScreenReason(text: String): String? = VisibleScreen.sensitiveRole(text)

internal fun Observation.checked(image: ModelImage? = null) =
    CheckedTargetAppScreen(Json.encodeToJsonElement(this).jsonObject, image)
