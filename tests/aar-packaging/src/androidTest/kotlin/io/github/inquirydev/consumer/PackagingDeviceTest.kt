package io.github.inquirydev.consumer

import android.os.Process
import android.system.Os
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class PackagingDeviceTest {
    @Test fun loadsPublishedNativeLibrariesInTheTargetProcess() {
        val arguments = InstrumentationRegistry.getArguments()
        val pageSize = requireNotNull(arguments.getString("pageSize")).toLong()
        assertEquals(pageSize, Os.sysconf(OsConstants._SC_PAGESIZE))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val flavor = context.packageName.substringAfterLast('.')
        val bridge = flavor in setOf("native", "full") && arguments.getString("bridge") != "false"
        val ocr = flavor == "full"
        val classes = mapOf(
            "io.github.inquirydev.Inquiry" to true,
            "io.github.inquirydev.openai.OpenAiModelClient" to true,
            "io.github.inquirydev.anthropic.AnthropicModelClient" to true,
            "io.github.inquirydev.nativebridge.NativeHostTools" to bridge,
            "io.github.inquirydev.ui.ScreenObservationService" to (flavor in setOf("automation", "full")),
            "io.github.inquirydev.ui.screenshot.UiScreenshot" to ocr,
        )
        for ((name, expected) in classes) {
            val present = try {
                Class.forName(name, false, context.classLoader)
                true
            } catch (_: ClassNotFoundException) {
                false
            }
            assertEquals(name, expected, present)
        }
        if (bridge) {
            assertEquals(true, Process.is64Bit())
            System.loadLibrary("inquiry")
        }
        if (ocr) {
            System.loadLibrary("mlkit_google_ocr_pipeline")
        }
    }
}
