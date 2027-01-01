package io.github.inquirydev.ui

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View

internal fun touch(view: View, flags: Int = 0, obscuredMove: Boolean = false) {
    val now = SystemClock.uptimeMillis()
    val pointer = MotionEvent.PointerProperties().apply {
        id = 0
        toolType = MotionEvent.TOOL_TYPE_FINGER
    }
    val coords = MotionEvent.PointerCoords().apply {
        x = view.width / 2f
        y = view.height / 2f
        pressure = 1f
        size = 1f
    }
    val actions = listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)
    for (action in actions) {
        val eventFlags = if (!obscuredMove || action == MotionEvent.ACTION_MOVE) flags else 0
        val event = MotionEvent.obtain(now, now, action, 1, arrayOf(pointer), arrayOf(coords),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, eventFlags)
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }
}
