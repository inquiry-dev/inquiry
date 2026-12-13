@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui.screenshot

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import io.github.inquirydev.CheckedTargetAppScreen
import io.github.inquirydev.ModelImage
import io.github.inquirydev.ScreenshotCapability
import io.github.inquirydev.ui.ScreenMarker
import io.github.inquirydev.ui.ScreenshotWindow
import io.github.inquirydev.ui.TargetWindowCapture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineOcrDeviceTest {
    @Test fun bundledModelsCheckSyntheticScreensWithoutInternetPermission() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        for (app in listOf(instrumentation.context, context)) {
            assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.INTERNET))
        }
        assertEquals(1, Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0))
        assertTrue(context.getSystemService(ConnectivityManager::class.java).allNetworks.isEmpty())

        val clear = listOf(
            Fixture("mixed", listOf("Delivery status", "已完成配送", "包裹已签收", "配達完了", "배송 완료")),
            Fixture("traditional", listOf("已完成配送"), Style.SMALL),
            Fixture("simplified", listOf("包裹已签收"), Style.DARK),
            Fixture("english", listOf("Delivery status"), Style.PATH),
            Fixture("japanese", listOf("配達完了"), Style.IMAGE),
            Fixture("korean", listOf("배송 완료")),
        )
        val sensitive = listOf(
            Fixture("traditional-sensitive", listOf("驗證碼"), Style.SMALL, "verification_code"),
            Fixture("simplified-sensitive", listOf("验证码"), Style.DARK, "verification_code"),
            Fixture("english-sensitive", listOf("Verification code"), Style.PATH, "verification_code"),
            Fixture("japanese-sensitive", listOf("認証コード"), Style.IMAGE, "verification_code"),
            Fixture("korean-sensitive", listOf("인증 번호"), Style.DARK, "verification_code"),
            Fixture("mixed-sensitive", listOf("Delivery status", "配達完了", "카드 번호"),
                Style.IMAGE, "payment_credentials"),
        )
        val blank = Fixture("blank", emptyList(), reason = "ocr_incomplete")
        val failures = mutableListOf<String>()
        val warm = mutableListOf<Long>()
        var fixturesPassed = 0
        var sensitiveBlocked = 0
        var startupMs = 0L
        var openStarted = 0L
        var openMs = 0L
        val baseline = Debug.getPss()
        val peak = AtomicLong(baseline)
        val sampler = Executors.newSingleThreadScheduledExecutor()
        sampler.scheduleWithFixedDelay({ peak.accumulateAndGet(Debug.getPss(), ::maxOf) },
            0, 50, TimeUnit.MILLISECONDS)
        try {
            CheckedCaptureSession(state = { state ->
                if (state == ScreenshotCapability.Initializing) openStarted = SystemClock.elapsedRealtime()
                if (state == ScreenshotCapability.Ready && openStarted != 0L && openMs == 0L) {
                    openMs = (SystemClock.elapsedRealtime() - openStarted).coerceAtLeast(1)
                }
            }).use { session ->
                for (fixture in clear + sensitive + blank) {
                    val outcome = checkFixture(session, fixture)
                    if (fixture == clear.first() && outcome.passed) startupMs = outcome.elapsedMs
                    if (outcome.passed) {
                        fixturesPassed++
                        if (fixture in sensitive) sensitiveBlocked++
                    } else {
                        failures += fixture.id
                    }
                }
                // Each warm sample checks all three recognizers and encodes a numbered frame.
                repeat(5) {
                    for (fixture in clear) {
                        val outcome = checkFixture(session, fixture)
                        if (outcome.passed) warm += outcome.elapsedMs else failures += "warm-${fixture.id}"
                    }
                }
            }
        } finally {
            sampler.shutdownNow()
            assertTrue(sampler.awaitTermination(5, TimeUnit.SECONDS))
        }
        var deadlineMs = 0L
        var faultsPassed = false
        try {
            deadlineMs = withTimeout(15_000) { verifyFaults() }
            faultsPassed = true
        } finally {
            // Fixed fields only. Keep bitmap bytes, OCR output, and tool results out of the report.
            val record = JSONObject()
                .put("version", 1)
                .put("model", Build.MODEL)
                .put("android", Build.VERSION.RELEASE)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("play_services", hasPlayServices(context))
                .put("fixtures_passed", fixturesPassed)
                .put("sensitive_blocked", sensitiveBlocked)
                .put("startup_ms", startupMs)
                .put("clients_open_ms", openMs)
                .put("warm_ms", JSONArray(warm))
                .put("peak_extra_pss_kib", if (baseline > 0) peak.get() - baseline else 0)
                .put("deadline_ms", deadlineMs)
                .put("faults_passed", faultsPassed)
            instrumentation.sendStatus(2, Bundle().apply { putString("inquiry_ocr", record.toString()) })
        }
        assertTrue("8 s deadline plus scheduler tolerance exceeded", deadlineMs in 7_950..8_250)
        assertTrue("Failed synthetic cases: ${failures.joinToString()}", failures.isEmpty())
    }

    @Suppress("DEPRECATION")
    private fun hasPlayServices(context: Context): Boolean = try {
        context.packageManager.getPackageInfo("com.google.android.gms", 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private suspend fun checkFixture(session: CheckedCaptureSession, fixture: Fixture): Outcome {
        val window = FixtureWindow(render(fixture))
        val start = SystemClock.elapsedRealtime()
        val result = session.check(window)
        val elapsed = SystemClock.elapsedRealtime() - start
        val expectedStatus = when (fixture.reason) {
            null -> "screenshot_observed"
            "ocr_incomplete" -> "unreadable"
            else -> "waiting_for_user"
        }
        val expectedKeys = if (fixture.reason == null) setOf("status") else setOf("status", "reason")
        val passed = result.field("status") == expectedStatus && result.field("reason") == fixture.reason &&
            result.observation.keys == expectedKeys && (result.image != null) == (fixture.reason == null) &&
            window.bitmap.isRecycled
        if (window.captures == 0) window.bitmap.recycle()
        return Outcome(elapsed, passed)
    }

    private suspend fun verifyFaults(): Long {
        verifyInitializationFailure("ocr_models_missing", 1) { throw ModelsMissing() }
        verifyInitializationFailure("ocr_initialization_failed", 2) { throw TemporaryInitializationFailure() }

        var recoveryOpened = 0
        var recoveryClosed = 0
        CheckedCaptureSession(state = {}, open = {
            recoveryOpened++
            textChecks(onClose = { recoveryClosed++ }) { throw OutOfMemoryError() }
        }).use { session ->
            val window = FixtureWindow(render(Fixture("memory", emptyList())))
            requireWithheld(session.check(window), "screenshot_memory")
            assertTrue(window.bitmap.isRecycled)
        }
        assertEquals(1, recoveryOpened)
        assertEquals(1, recoveryClosed)

        val entered = CompletableDeferred<Unit>()
        var cancelClosed = false
        CheckedCaptureSession(state = {}, open = {
            textChecks(onClose = { cancelClosed = true }) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }).use { session ->
            val window = FixtureWindow(render(Fixture("cancel", emptyList())))
            kotlinx.coroutines.coroutineScope {
                val pending = async { session.check(window) }
                entered.await()
                pending.cancelAndJoin()
            }
            assertEquals(0, window.releases)
            assertTrue(window.bitmap.isRecycled)
        }
        assertTrue(cancelClosed)

        var attempts = 0
        return CheckedCaptureSession(state = {}, open = {
            if (++attempts == 1) {
                delay(4_000)
                throw TemporaryInitializationFailure()
            }
            awaitCancellation()
        }).use { session ->
            val window = FixtureWindow(render(Fixture("timeout", emptyList())))
            val start = SystemClock.elapsedRealtime()
            requireWithheld(session.check(window), "screenshot_timeout")
            val elapsed = SystemClock.elapsedRealtime() - start
            assertEquals(2, attempts)
            assertTrue(window.bitmap.isRecycled)
            requireWithheld(session.check(window), "screenshot_timeout")
            assertEquals(1, window.captures)
            elapsed
        }
    }

    private suspend fun verifyInitializationFailure(reason: String, expectedAttempts: Int, open: suspend () -> TextChecks) {
        var attempts = 0
        CheckedCaptureSession(state = {}, open = {
            attempts++
            open()
        }).use { session ->
            val window = FixtureWindow(render(Fixture("initialization", emptyList())))
            repeat(2) { requireWithheld(session.check(window), reason) }
            assertEquals(1, window.captures)
            assertTrue(window.bitmap.isRecycled)
        }
        assertEquals(expectedAttempts, attempts)
    }

    private fun textChecks(onClose: () -> Unit, inspect: suspend () -> CheckResult) = object : TextChecks {
        override suspend fun inspect(frame: CaptureFrame) = inspect()
        override fun close() = onClose()
    }

    private fun requireWithheld(result: CheckedTargetAppScreen, reason: String) {
        assertTrue("Expected a withheld screenshot", result.image == null &&
            result.field("status") == "unreadable" && result.field("reason") == reason &&
            result.observation.keys == setOf("status", "reason"))
    }

    private fun CheckedTargetAppScreen.field(name: String) = observation[name]?.jsonPrimitive?.content

    private fun render(fixture: Fixture): Bitmap {
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val dark = fixture.style == Style.DARK
        val background = if (dark) Color.rgb(20, 27, 38) else Color.WHITE
        canvas.drawColor(background)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) Color.WHITE else Color.BLACK
            textSize = if (fixture.style == Style.SMALL) 26f else 54f
        }
        for ((index, line) in fixture.lines.withIndex()) {
            val y = 220f + index * 98f
            when (fixture.style) {
                Style.PATH -> {
                    val path = Path()
                    ink.getTextPath(line, 0, line.length, 72f, y, path)
                    canvas.drawPath(path, ink)
                }
                Style.IMAGE -> {
                    val label = Bitmap.createBitmap(936, 90, Bitmap.Config.ARGB_8888)
                    try {
                        label.eraseColor(background)
                        Canvas(label).drawText(line, 0f, 60f, ink)
                        canvas.drawBitmap(label, 72f, y - 60f, null)
                    } finally {
                        label.recycle()
                    }
                }
                else -> canvas.drawText(line, 72f, y, ink)
            }
        }
        return bitmap
    }

    private enum class Style { NORMAL, DARK, SMALL, PATH, IMAGE }

    private data class Fixture(
        val id: String,
        val lines: List<String>,
        val style: Style = Style.NORMAL,
        val reason: String? = null,
    )

    private data class Outcome(val elapsedMs: Long, val passed: Boolean)

    private class FixtureWindow(val bitmap: Bitmap) : ScreenshotWindow {
        var captures = 0
            private set
        var releases = 0
            private set

        override suspend fun capture(): TargetWindowCapture {
            check(++captures == 1)
            return TargetWindowCapture.Frame(bitmap, listOf(ScreenMarker(1, Rect(64, 1600, 300, 1640))))
        }

        override fun validate(): CheckedTargetAppScreen? = null
        override fun sensitive(reason: String) = result("waiting_for_user", reason)
        override fun failed(reason: String, allowTree: Boolean) = result("unreadable", reason)
        override fun checkedImage(image: ModelImage): CheckedTargetAppScreen {
            releases++
            return result("screenshot_observed", image = image)
        }

        private fun result(status: String, reason: String? = null, image: ModelImage? = null) =
            CheckedTargetAppScreen(buildJsonObject {
                put("status", status)
                if (reason != null) put("reason", reason)
            }, image)
    }
}
