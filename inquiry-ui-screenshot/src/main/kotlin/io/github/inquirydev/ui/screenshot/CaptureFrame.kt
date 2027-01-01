@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui.screenshot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import io.github.inquirydev.ModelImage
import io.github.inquirydev.ui.ScreenMarker
import java.io.ByteArrayOutputStream
import java.util.Base64

internal class CaptureFrame(private val bitmap: Bitmap) : AutoCloseable {
    private var references = 1

    @Synchronized
    fun acquire(): Bitmap {
        check(references > 0)
        references++
        return bitmap
    }

    @Synchronized
    fun release() {
        if (--references == 0) bitmap.recycle()
    }

    override fun close() = release()
}

internal fun encodeNumberedFrame(bitmap: Bitmap, markers: List<ScreenMarker>): ModelImage? {
    val canvas = Canvas(bitmap)
    val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = (bitmap.width / 42f).coerceIn(18f, 40f)
        textAlign = Paint.Align.CENTER
    }
    val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(18, 48, 76) }
    val radius = ink.textSize
    if (bitmap.width < 2 * radius || bitmap.height < 2 * radius) return null
    for ((number, bounds) in markers) {
        if (bounds.left < 0 || bounds.top < 0 || bounds.right > bitmap.width || bounds.bottom > bitmap.height) {
            return null
        }
        val x = bounds.left.toFloat().coerceIn(radius, bitmap.width - radius)
        val y = bounds.top.toFloat().coerceIn(radius, bitmap.height - radius)
        canvas.drawCircle(x, y, radius, badge)
        canvas.drawText(number.toString(), x, y - (ink.ascent() + ink.descent()) / 2, ink)
    }
    val png = ByteArrayOutputStream()
    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)) return null
    return ModelImage("image/png", Base64.getEncoder().encodeToString(png.toByteArray()))
}
