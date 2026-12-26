package io.github.inquirydev.host

import io.github.inquirydev.ModelClient

/** Play variants have neither the Logistics reader nor its scripted models. */
internal class LogisticsDemo {
    fun models() = emptyMap<String, () -> ModelClient>()
    fun install(host: HostApplication) = Unit
}
