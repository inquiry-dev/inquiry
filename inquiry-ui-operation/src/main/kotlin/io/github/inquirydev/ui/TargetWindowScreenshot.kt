@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui

import android.graphics.Bitmap
import android.graphics.Rect
import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.InternalScreenCaptureApi
import io.github.inquirydev.ModelImage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

@InternalScreenCaptureApi
data class ScreenMarker(val number: Int, val bounds: Rect)

/** One consented frame, scoped to the approved foreground window. The caller owns the bitmap. */
@InternalScreenCaptureApi
sealed interface TargetWindowCapture {
    data class Frame(@get:JvmSynthetic val bitmap: Bitmap, val markers: List<ScreenMarker>) : TargetWindowCapture
    data class Failed(val reason: String) : TargetWindowCapture
}

/** Implemented by the optional screenshot module. A session belongs to one Task. */
@InternalScreenCaptureApi
interface ScreenshotSession : AutoCloseable {
    @JvmSynthetic suspend fun check(window: ScreenshotWindow): CheckedTargetAppScreen
}

/** One approved read. Implemented by the scoped UI Operation service. */
@InternalScreenCaptureApi
interface ScreenshotWindow {
    @JvmSynthetic suspend fun capture(): TargetWindowCapture
    @JvmSynthetic fun validate(): CheckedTargetAppScreen?
    @JvmSynthetic fun sensitive(reason: String): CheckedTargetAppScreen
    @JvmSynthetic fun failed(reason: String, allowTree: Boolean = false): CheckedTargetAppScreen
    @JvmSynthetic fun checkedImage(image: ModelImage): CheckedTargetAppScreen
}

/** Classify OCR text on-device using the same sensitive roles as the visible tree. */
@JvmSynthetic
@InternalScreenCaptureApi
fun sensitiveScreenReason(text: String): String? = VisibleScreen.sensitiveRole(text)

internal fun Observation.checked(image: ModelImage? = null) =
    CheckedTargetAppScreen(Json.encodeToJsonElement(this).jsonObject, image)
