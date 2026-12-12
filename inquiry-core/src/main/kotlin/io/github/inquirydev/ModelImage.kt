package io.github.inquirydev

import kotlinx.serialization.Serializable

@Serializable
data class ModelImage(val mimeType: String, val base64: String)
