import io.github.inquirydev.*
import kotlinx.coroutines.flow.first

internal const val tool = "read_notes"
internal const val schema = """{"type":"object","properties":{"id":{"type":"string"}},"required":["id"]}"""
internal const val mime = "text/plain"
internal val rememberedApproval = Approval.Required("Read notes", ApprovalScope.Always)

internal suspend fun Inquiry.follow(parent: String, instruction: String): TaskHandle =
    (followUp(parent, TaskRequest(instruction, "local")) as FollowUpResult.Started).task

internal suspend fun TaskHandle.approval(): ApprovalRequest =
    checkNotNull(state.first { it.pendingApproval != null || it.result != null }.pendingApproval)
