package io.github.inquirydev

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

enum class ApprovalScope { Once, Task, Always }

class ApprovalPolicy internal constructor(
    internal val mode: Approval,
    internal val maximum: ApprovalScope = ApprovalScope.Once,
    internal val message: ((JsonObject) -> String)? = null,
    internal val fixed: String? = null,
)

enum class Approval {
    None, Required;

    companion object {
        fun Required(message: String, maximum: ApprovalScope = ApprovalScope.Once): ApprovalPolicy {
            require(message.isNotBlank())
            return ApprovalPolicy(Required, maximum, fixed = message)
        }

        fun Required(maximum: ApprovalScope = ApprovalScope.Once, message: (JsonObject) -> String) =
            ApprovalPolicy(Required, maximum, message)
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
