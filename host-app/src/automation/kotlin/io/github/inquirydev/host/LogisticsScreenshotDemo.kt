package io.github.inquirydev.host

import android.content.ComponentName
import android.content.Context
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ScreenshotCapability

internal object LogisticsScreenshotDemo {
    const val installed = false

    @Suppress("UNUSED_PARAMETER")
    fun install(
        context: Context,
        inquiry: Inquiry,
        target: ComponentName,
        isTrustedTarget: () -> Boolean,
    ): () -> ScreenshotCapability = { ScreenshotCapability.query(context) }
}
