package io.github.inquirydev.ui.screenshot

import android.content.ComponentName
import android.content.Context
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.ui.TargetWindowScreenshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Optional, on-device screenshot checks for the non-Play synthetic logistics demo. */
object UiScreenshot {
    fun install(
        context: Context,
        inquiry: Inquiry,
        name: String,
        target: ComponentName,
        isTrustedTarget: () -> Boolean,
    ): Installation {
        val installation = Installation(context.applicationContext)
        TargetWindowScreenshot.install(context, inquiry, name, target, isTrustedTarget, installation::session)
        return installation
    }

    class Installation internal constructor(private val app: Context) {
        private val state = MutableStateFlow<ScreenshotCapability>(ScreenshotCapability.Ready)
        val checks = state.asStateFlow()

        fun capability(): ScreenshotCapability = when (val platform = TargetWindowScreenshot.capability(app)) {
            ScreenshotCapability.Ready -> state.value
            else -> platform
        }

        internal fun session() = CheckedCaptureSession(state = { state.value = it })
    }
}
