package io.github.inquirydev.host

import android.content.Context
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ui.screenshot.UiScreenshot

internal object LogisticsScreenshotDemo {
    const val installed = true

    fun install(context: Context, inquiry: Inquiry) =
        UiScreenshot.install(context, inquiry, CAPTURE_LOGISTICS_SCREEN)::capability
}
