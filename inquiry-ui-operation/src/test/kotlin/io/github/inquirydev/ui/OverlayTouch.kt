package io.github.inquirydev.ui

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View

internal fun touch(view: View) {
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
    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)) {
        val event = MotionEvent.obtain(now, now, action, 1, arrayOf(pointer), arrayOf(coords),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }
}
