package io.github.inquirydev

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

enum class ApprovalScope { Once, Task, Always }

class Approval private constructor(
    internal val maximum: ApprovalScope,
    internal val message: ((JsonObject) -> String)?,
    internal val fixed: String? = null,
) {
    companion object {
        @JvmField val None = Approval(ApprovalScope.Once, null)
        @JvmField val Required = Approval(ApprovalScope.Once, null)

        fun Required(message: String, maximum: ApprovalScope = ApprovalScope.Once): Approval {
            require(message.isNotBlank())
            return Approval(maximum, null, message)
        }

        fun Required(maximum: ApprovalScope = ApprovalScope.Once, message: (JsonObject) -> String) =
            Approval(maximum, message)
    }
}

@Serializable
data class ApprovalRequest(
    val id: String,
    val toolCallId: String,
    val toolName: String,
    val message: String,
    val maximum: ApprovalScope,
    val expiresAtEpochMillis: Long,
)

sealed interface ApprovalDecision {
    data class Allow(val scope: ApprovalScope = ApprovalScope.Once) : ApprovalDecision
    data object Reject : ApprovalDecision
}
