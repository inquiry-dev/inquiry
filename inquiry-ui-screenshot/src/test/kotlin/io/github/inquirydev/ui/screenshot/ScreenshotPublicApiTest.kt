package io.github.inquirydev.ui.screenshot

import io.github.inquirydev.Inquiry
import io.github.inquirydev.HostTools
import io.github.inquirydev.ui.ScreenObservationService
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotPublicApiTest {
    @Test fun appCannotInstallItsOwnReaderOrReceiveAnUncheckedWindow() {
        val replaceableReaders = Inquiry::class.java.methods.filter {
            it.name.startsWith("registerTargetAppScreenshot") &&
                it.parameterTypes.any { type -> type.name.startsWith("kotlin.jvm.functions.") }
        }
        val oldCapture = runCatching {
            Class.forName("io.github.inquirydev.ui.TargetWindowScreenshot")
        }.getOrNull()
        val uncheckedCapture = oldCapture?.methods.orEmpty().filter {
            !it.isSynthetic && it.name in setOf("capture", "checkedImage")
        }
        val windowArming = ScreenObservationService::class.java.methods.filter {
            !it.isSynthetic && it.name.startsWith("awaitScreenshot")
        }
        val exposed = replaceableReaders + uncheckedCapture + windowArming
        assertTrue(
            "Host API exposes screenshot pipeline substitution or unchecked pixels: " +
                exposed.joinToString(),
            exposed.isEmpty(),
        )
    }

    @Test fun sdkImageRegistrationAndAttachmentAreHiddenFromJavaCallers() {
        val core = Inquiry::class.java.packageName
        val exposed = listOf(
            HostTools::class.java to "registerTargetAppReader",
            Class.forName("$core.TargetAppReader") to "register",
            Class.forName("$core.ScreenAttachment") to "setImage",
            Class.forName("$core.ModelScreens") to "setImage",
        ).flatMap { (type, prefix) ->
            type.methods.filter { !it.isSynthetic && it.name.startsWith(prefix) }
        }
        assertTrue("Java callers can replace a reader or set the SDK image: $exposed", exposed.isEmpty())
    }
}
