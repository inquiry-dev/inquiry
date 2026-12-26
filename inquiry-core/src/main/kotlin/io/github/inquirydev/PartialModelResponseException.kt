package io.github.inquirydev

/**
 * An incomplete response the Harness may retry within the Task limits.
 * Report the latest cumulative [usage] for this attempt, or null if unavailable.
 * For failures before content, [retryAfterMillis] can request a minimum wait.
 * The Harness checks Task limits first and declines waits over 30 seconds.
 */
class PartialModelResponseException(
    val usage: TokenUsage?,
    val reason: Reason,
    val retryAfterMillis: Long?,
) : Exception("Incomplete model response") {
    @JvmOverloads
    constructor(usage: TokenUsage? = null, reason: Reason = Reason.Incomplete) : this(usage, reason, null)

    enum class Reason { Incomplete, OutputLimit, ContextLimit }
}
