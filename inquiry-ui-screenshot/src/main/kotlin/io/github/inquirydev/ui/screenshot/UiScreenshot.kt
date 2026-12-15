@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui.screenshot

import android.content.Context
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.ui.screenshotCaptureCapability
import kotlinx.coroutines.flow.StateFlow

/** Optional, on-device screenshot checks for the non-Play synthetic logistics demo. */
object UiScreenshot {
    fun install(
        context: Context,
        inquiry: Inquiry,
        name: String,
    ): Installation = Installation(context.applicationContext, inquiry.registerTargetAppScreenshot(name))

    class Installation internal constructor(
        private val app: Context,
        val checks: StateFlow<ScreenshotCapability>,
    ) {
        fun capability(): ScreenshotCapability = when (val platform = screenshotCaptureCapability(app)) {
            ScreenshotCapability.Ready -> checks.value
            else -> platform
        }
    }
}
