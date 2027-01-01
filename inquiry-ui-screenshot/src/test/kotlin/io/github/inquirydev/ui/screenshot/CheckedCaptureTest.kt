@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui.screenshot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.ModelImage
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.ui.ScreenMarker
import io.github.inquirydev.ui.ScreenshotWindow
import io.github.inquirydev.ui.TargetWindowCapture
import io.github.inquirydev.ui.sensitiveScreenReason
import java.util.Base64
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class CheckedCaptureTest {
    @Test fun checkedFramePreservesDimensionsAndReusesReadersUntilTaskEnds() = runBlocking {
        var opened = 0
        var closed = 0
        CheckedCaptureSession(state = {}, open = {
            opened++
            fakeChecks({ frame ->
                val bitmap = frame.acquire()
                try {
                    assertEquals(180 to 240, bitmap.width to bitmap.height)
                    CheckResult.Clear(true)
                } finally {
                    frame.release()
                }
            }, { closed++ })
        }).use { session ->
            repeat(2) {
                val bitmap = Bitmap.createBitmap(180, 240, Bitmap.Config.ARGB_8888)
                val result = session.check(window(TargetWindowCapture.Frame(bitmap, listOf(
                    ScreenMarker(1, Rect(20, 50, 150, 90)),
                ))))
                val image = requireNotNull(result.image)
                val png = Base64.getDecoder().decode(image.base64)
                val decoded = BitmapFactory.decodeByteArray(png, 0, png.size)
                assertNotNull(decoded)
                assertEquals("image/png", image.mimeType)
                assertEquals(180 to 240, decoded.width to decoded.height)
                assertTrue(bitmap.isRecycled)
                decoded.recycle()
            }
            assertEquals(1, opened)
            assertEquals(0, closed)
        }
        assertEquals(1, closed)
    }

    @Test fun secureWindowNeverReachesOcrAndNeverFallsBackToTree() = runTest {
        CheckedCaptureSession(state = {}, open = {
            throw AssertionError("Protected windows must never start OCR")
        }).use { session ->
            val result = session.check(window(TargetWindowCapture.Failed("protected_window")))
            assertEquals("waiting_for_user", result.field("status"))
            assertEquals("protected_window", result.field("reason"))
            assertNull(result.image)
        }
    }

    @Test fun sensitivePixelsProduceOnlyTheHandoffReason() = runTest {
        val bitmap = Bitmap.createBitmap(180, 240, Bitmap.Config.ARGB_8888)
        val syntheticText = "認証コード 123456"
        CheckedCaptureSession(state = {}, open = {
            fakeChecks({ CheckResult.Sensitive(requireNotNull(sensitiveScreenReason(syntheticText))) })
        }).use { session ->
            val result = session.check(window(TargetWindowCapture.Frame(bitmap, emptyList())))
            assertEquals("waiting_for_user", result.field("status"))
            assertEquals("verification_code", result.field("reason"))
            assertEquals(setOf("status", "reason"), result.observation.keys)
            assertNull(result.image)
            assertTrue(bitmap.isRecycled)
        }
    }

    @Test fun deadlineIncludesInitializationAndRetryAndDisablesTheRestOfTheTask() = runTest {
        var calls = 0
        val states = mutableListOf<ScreenshotCapability>()
        val bitmap = Bitmap.createBitmap(180, 240, Bitmap.Config.ARGB_8888)
        CheckedCaptureSession(state = { states += it }, open = {
            kotlinx.coroutines.delay(5_000)
            if (++calls == 1) throw TemporaryInitializationFailure()
            error("Retry must run inside the initial deadline")
        }).use { session ->
            val target = window(TargetWindowCapture.Frame(bitmap, emptyList()))
            val result = session.check(target)
            assertEquals("screenshot_timeout", result.field("reason"))
            assertNull(result.image)
            assertEquals(8_000L, testScheduler.currentTime)
            assertTrue(bitmap.isRecycled)
            assertEquals(result.observation, session.check(target).observation)
            assertEquals(listOf(ScreenshotCapability.Initializing,
                ScreenshotCapability.Unavailable("Screenshot processing exceeded eight seconds.")), states)
        }
    }

    @Test fun cancellationDiscardsTheFrameAndClosesReadersAtTaskEnd() = runTest {
        val bitmap = Bitmap.createBitmap(180, 240, Bitmap.Config.ARGB_8888)
        var closed = false
        val session = CheckedCaptureSession(state = {}, open = {
            fakeChecks({ awaitCancellation() }, { closed = true })
        })
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            session.check(window(TargetWindowCapture.Frame(bitmap, emptyList())))
        }
        result.cancelAndJoin()
        session.close()
        assertTrue(bitmap.isRecycled)
        assertTrue(closed)
    }

    @Test fun aLateRecognizerResultCannotAttachAnImage() = runTest {
        val bitmap = Bitmap.createBitmap(180, 240, Bitmap.Config.ARGB_8888)
        val nativeResult = CompletableDeferred<CheckResult>()
        CheckedCaptureSession(state = {}, open = {
            fakeChecks({ nativeResult.await() })
        }).use { session ->
            val result = session.check(window(TargetWindowCapture.Frame(bitmap, emptyList())))
            nativeResult.complete(CheckResult.Clear(true))
            assertEquals("screenshot_timeout", result.field("reason"))
            assertNull(result.image)
            assertTrue(bitmap.isRecycled)
        }
    }

    @Test fun aCaptureThatDoesNotReturnExpiresBeforeAnyRecognizerStarts() = runTest {
        val target = object : ScreenshotWindow by window(TargetWindowCapture.Failed("unused")) {
            override suspend fun capture(): TargetWindowCapture = awaitCancellation()
        }
        CheckedCaptureSession(state = {}, open = {
            throw AssertionError("There is no frame to check")
        }).use { session ->
            val result = session.check(target)
            assertEquals(8_000L, testScheduler.currentTime)
            assertEquals("screenshot_timeout", result.field("reason"))
            assertNull(result.image)
        }
    }

    @Test fun missingModelsDoNotRetryAndCaptureErrorsCanOnlyReturnAValidatedTree() = runTest {
        var attempts = 0
        CheckedCaptureSession(state = {}, open = {
            attempts++
            throw ModelsMissing()
        }).use { session ->
            val bitmap = Bitmap.createBitmap(180, 240, Bitmap.Config.ARGB_8888)
            val target = window(TargetWindowCapture.Frame(bitmap, emptyList()))
            repeat(2) { assertEquals("ocr_models_missing", session.check(target).field("reason")) }
            assertTrue(bitmap.isRecycled)
        }
        assertEquals(1, attempts)
        CheckedCaptureSession(state = {}, open = {
            fakeChecks({ error("Failed captures have no pixels") })
        }).use { session ->
            for (reason in listOf("capture_interval", "capture_failed")) {
                val result = session.check(window(TargetWindowCapture.Failed(reason)))
                assertEquals("observed", result.field("status"))
                assertEquals(reason, result.field("reason"))
                assertNull(result.image)
            }
            for (invalid in listOf(false, true)) {
                val result = session.check(window(TargetWindowCapture.Failed("window_changed"), invalidAfterCapture = invalid))
                assertEquals("unreadable", result.field("status"))
                assertEquals("window_changed", result.field("reason"))
                assertNull(result.image)
            }
        }
    }

    @Test fun aWindowChangeDuringRecognitionDiscardsEvenAClearFrame() = runTest {
        val bitmap = Bitmap.createBitmap(180, 240, Bitmap.Config.ARGB_8888)
        var changed = false
        val target = window(TargetWindowCapture.Frame(bitmap, emptyList()), isStale = { changed })
        CheckedCaptureSession(state = {}, open = {
            fakeChecks({
                changed = true
                CheckResult.Clear(true)
            })
        }).use { session ->
            val result = session.check(target)
            assertEquals("window_changed", result.field("reason"))
            assertNull(result.image)
            assertTrue(bitmap.isRecycled)
        }
    }

    private fun fakeChecks(inspect: suspend (CaptureFrame) -> CheckResult, close: () -> Unit = {}) =
        object : TextChecks {
            override suspend fun inspect(frame: CaptureFrame) = inspect.invoke(frame)
            override fun close() = close.invoke()
        }

    private fun window(
        capture: TargetWindowCapture,
        invalidAfterCapture: Boolean = false,
        isStale: () -> Boolean = { false },
    ) = object : ScreenshotWindow {
        private var captured = false

        override suspend fun capture(): TargetWindowCapture {
            check(!captured)
            captured = true
            return capture
        }

        override fun validate() = if (isStale() || captured && invalidAfterCapture) failed("window_changed") else null

        override fun sensitive(reason: String) = screen("waiting_for_user", reason)
        override fun failed(reason: String, allowTree: Boolean) = screen(if (allowTree) "observed" else "unreadable", reason)
        override fun checkedImage(image: ModelImage) =
            CheckedTargetAppScreen(buildJsonObject { put("status", "screenshot_observed") }, image)
    }

    private fun screen(status: String, reason: String) = CheckedTargetAppScreen(buildJsonObject {
        put("status", status)
        put("reason", reason)
    })

    private fun CheckedTargetAppScreen.field(name: String) = observation[name]?.jsonPrimitive?.content
}
