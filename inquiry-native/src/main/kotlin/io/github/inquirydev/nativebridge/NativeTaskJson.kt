package io.github.inquirydev.nativebridge

import io.github.inquirydev.ApprovalDecision
import io.github.inquirydev.TaskEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

internal val taskJson = Json { encodeDefaults = true }

internal inline fun taskMessage(
    kind: String,
    taskId: String?,
    fields: JsonObjectBuilder.() -> Unit = {},
): JsonObject = buildJsonObject {
    put("version", 1)
    put("kind", kind)
    if (taskId != null) put("taskId", taskId)
    fields()
}

internal inline fun <reified T> JsonObjectBuilder.value(key: String, value: T) {
    put(key, taskJson.encodeToJsonElement(value))
}

internal fun TaskEvent.toNativeMessage(taskId: String): JsonObject {
    val kind = when (this) {
        is TaskEvent.Snapshot -> "snapshot"
        is TaskEvent.Step -> "step"
        is TaskEvent.TextDelta -> "textDelta"
        is TaskEvent.NetworkWaiting -> "networkWaiting"
        is TaskEvent.NetworkRestored -> "networkRestored"
        is TaskEvent.Paused -> "paused"
        is TaskEvent.Resumed -> "resumed"
        is TaskEvent.Tool.Call -> "toolCall"
        is TaskEvent.Tool.Result -> "toolResult"
        is TaskEvent.QuestionAsked -> "questionAsked"
        is TaskEvent.QuestionAnswered -> "questionAnswered"
        is TaskEvent.ApprovalRequested -> "approvalRequested"
        is TaskEvent.ApprovalResolved -> "approvalResolved"
        is TaskEvent.HostUiRequested -> "hostUiRequested"
        is TaskEvent.HostUiReturned -> "hostUiReturned"
        is TaskEvent.Finished -> "finished"
        is TaskEvent.Tool -> "tool"
    }
    return taskMessage(kind, taskId) {
        put("stepId", stepId)
        if (this@toNativeMessage is TaskEvent.Tool) put("toolCallId", toolCallId)
        when (this@toNativeMessage) {
            is TaskEvent.Snapshot -> {
                put("text", text)
                value("steps", steps)
                value("pendingQuestion", pendingQuestion)
                value("pendingApproval", pendingApproval)
                value("pendingHostUi", pendingHostUi)
                value("pendingNetworkWait", pendingNetworkWait)
                value("pauseReason", pauseReason)
            }
            is TaskEvent.TextDelta -> put("text", text)
            is TaskEvent.NetworkWaiting -> value("wait", wait)
            is TaskEvent.Paused -> value("reason", reason)
            is TaskEvent.Tool.Call -> value("call", call)
            is TaskEvent.Tool.Result -> value("result", result)
            is TaskEvent.QuestionAsked -> value("question", question)
            is TaskEvent.QuestionAnswered -> value("answer", answer)
            is TaskEvent.ApprovalRequested -> value("request", request)
            is TaskEvent.ApprovalResolved -> {
                put("requestId", requestId)
                put("decision", buildJsonObject {
                    when (val resolved = decision) {
                        is ApprovalDecision.Allow -> {
                            put("kind", "allow")
                            put("scope", resolved.scope.name)
                        }
                        ApprovalDecision.Reject -> put("kind", "reject")
                    }
                })
            }
            is TaskEvent.HostUiRequested -> value("request", request)
            is TaskEvent.HostUiReturned -> value("request", request)
            is TaskEvent.Finished -> value("result", result)
            is TaskEvent.Step, is TaskEvent.Tool, is TaskEvent.NetworkRestored, is TaskEvent.Resumed -> Unit
        }
    }
}
