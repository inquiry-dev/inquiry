package io.github.inquirydev

/** A retryable stream break after text or tool data arrived, even before a complete call was emitted. */
class PartialModelResponseException : Exception("Incomplete model response")
