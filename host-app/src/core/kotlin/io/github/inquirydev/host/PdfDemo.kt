package io.github.inquirydev.host

import io.github.inquirydev.ModelClient

internal object PdfDemo {
    const val enabled = false
    fun models(app: HostApplication) = emptyMap<String, () -> ModelClient>()
    fun install(app: HostApplication) = false
}
