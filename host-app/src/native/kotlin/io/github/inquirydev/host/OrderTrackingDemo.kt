package io.github.inquirydev.host

import android.content.Context
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelClient
import io.github.inquirydev.TaskRequest

internal object OrderTrackingDemo {
    const val enabled = false
    fun install(host: Context, inquiry: Inquiry) = Unit
    fun request(): TaskRequest? = null
    fun models() = emptyMap<String, () -> ModelClient>()
}
