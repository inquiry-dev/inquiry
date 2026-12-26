package io.github.inquirydev

/**
 * An incomplete response the Harness may retry within the Task limits.
 * Report the latest cumulative [usage] for this attempt, or null if unavailable.
 */
class PartialModelResponseException @JvmOverloads constructor(
    val usage: TokenUsage? = null,
    val reason: Reason = Reason.Incomplete,
) : Exception("Incomplete model response") {
    enum class Reason { Incomplete, OutputLimit, ContextLimit }
}
