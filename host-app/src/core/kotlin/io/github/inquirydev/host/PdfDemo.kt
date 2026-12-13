package io.github.inquirydev.host

import io.github.inquirydev.ModelClient

internal object PdfDemo {
    const val enabled = false
    val models = emptyMap<String, () -> ModelClient>()
    fun install(app: HostApplication) = false
}
