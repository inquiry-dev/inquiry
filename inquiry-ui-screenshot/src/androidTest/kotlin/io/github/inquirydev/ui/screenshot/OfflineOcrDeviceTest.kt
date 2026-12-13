@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui.screenshot

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.ModelImage
import io.github.inquirydev.ui.ScreenshotWindow
import io.github.inquirydev.ui.TargetWindowCapture
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Uses the production three-recognizer release gate with generated pixels in the test APK. */
class OfflineOcrDeviceTest {
    @Test fun bundledModelsCheckSyntheticScreensWithoutInternetPermission() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        for (context in listOf(instrumentation.context, instrumentation.targetContext)) {
            assertEquals(PackageManager.PERMISSION_DENIED,
                context.checkSelfPermission(Manifest.permission.INTERNET))
        }
        val cases = listOf(
            Fixture("mixed clear", listOf("Delivery status", "已完成配送", "包裹已签收", "配達完了", "배송 완료")),
            Fixture("traditional Chinese", listOf("驗證碼 482731"), "verification_code"),
            Fixture("simplified Chinese", listOf("验证码 482731"), "verification_code"),
            Fixture("English", listOf("Verification code 482731"), "verification_code"),
            Fixture("Japanese", listOf("認証コード 482731"), "verification_code"),
            Fixture("Korean", listOf("인증 번호 482731"), "verification_code"),
            Fixture("mixed sensitive", listOf("Delivery", "配達完了", "카드 번호 7250"), "payment_credentials"),
            Fixture("blank", emptyList(), "ocr_incomplete"),
        )

        CheckedCaptureSession(state = {}).use { session ->
            for (fixture in cases) {
                val window = FixtureWindow(render(fixture.lines))
                val start = SystemClock.elapsedRealtime()
                val result = session.check(window)
                Log.i("InquiryOfflineOcr", "${fixture.name}: ${SystemClock.elapsedRealtime() - start} ms")
                val expectedStatus = when (fixture.reason) {
                    null -> "screenshot_observed"
                    "ocr_incomplete" -> "unreadable"
                    else -> "waiting_for_user"
                }
                assertEquals(fixture.name, expectedStatus, result.observation["status"]?.jsonPrimitive?.content)
                assertEquals(fixture.name, fixture.reason, result.observation["reason"]?.jsonPrimitive?.content)
                if (fixture.reason == null) assertNotNull(result.image) else assertNull(result.image)
                assertEquals(true, window.bitmap.isRecycled)
            }
        }
    }

    private fun render(lines: List<String>): Bitmap {
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(20, 27, 38))
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textSize = 54f
        }
        lines.forEachIndexed { index, line -> canvas.drawText(line, 72f, 220f + index * 98f, ink) }
        return bitmap
    }

    private data class Fixture(val name: String, val lines: List<String>, val reason: String? = null)

    private class FixtureWindow(val bitmap: Bitmap) : ScreenshotWindow {
        override suspend fun capture() = TargetWindowCapture.Frame(bitmap, emptyList())
        override fun validate(): CheckedTargetAppScreen? = null
        override fun sensitive(reason: String) = result("waiting_for_user", reason)
        override fun failed(reason: String, allowTree: Boolean) = result("unreadable", reason)
        override fun checkedImage(image: ModelImage) = result("screenshot_observed", image = image)

        private fun result(status: String, reason: String? = null, image: ModelImage? = null) =
            CheckedTargetAppScreen(buildJsonObject {
                put("status", status)
                if (reason != null) put("reason", reason)
            }, image)
    }
}
