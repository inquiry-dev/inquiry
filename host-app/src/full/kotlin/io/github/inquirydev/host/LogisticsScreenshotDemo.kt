package io.github.inquirydev.host

import android.content.ComponentName
import android.content.Context
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ui.screenshot.UiScreenshot

internal object LogisticsScreenshotDemo {
    const val installed = true

    fun install(context: Context, inquiry: Inquiry, target: ComponentName, isTrustedTarget: () -> Boolean) =
        UiScreenshot.install(context, inquiry, CAPTURE_LOGISTICS_SCREEN, target, isTrustedTarget)::capability
}
