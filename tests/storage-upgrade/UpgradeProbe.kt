import io.github.inquirydev.*
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

fun main(args: Array<String>) = runBlocking {
    val (action, directory, scenario) = args
    val root = File(directory)
    when (action) {
        "inspect" -> inspect(root, scenario)
        "resume" -> resume(root, scenario)
        "verify" -> verify(root, scenario)
        else -> error(action)
    }
    println("$action $scenario passed")
}

private suspend fun inspect(root: File, scenario: String) {
    val (originalId, childId, managedId, externalId, oldApprovalId) = root.ids()
    val inquiry = passive(root)
    val original = checkNotNull(inquiry.record(originalId))
    check((original.result as TaskResult.Completed).text == "Older SDK notes")
    check(original.steps.last().text == "Older SDK notes")
    val child = checkNotNull(inquiry.record(childId))
    check(child.conversationId == original.id && child.previousTaskId == original.id)
    val detached = checkNotNull(inquiry.get(child.id))
    check(detached.state.value.isInterrupted)
    check(inquiry.unfinished() == listOf(child))
    val files = inquiry.conversations.files(child.conversationId)
    check(files.read(managedId) == "managed notes")
    check(files.read(externalId) == "external notes")
    val trace = checkNotNull(inquiry.traces.get(child.id))
    check(trace.taskId == child.id)
    if (scenario == "revoked-approval") {
        check(trace.spans.any { it.operation == SpanOperation.Model && it.status == SpanStatus.Interrupted })
        check(inquiry.authorizations.list().single().id == oldApprovalId)
    } else {
        check(trace.spans.any { it.toolCallId == trace.callKey("old-call") })
        when (scenario) {
            "effect" -> check(child.steps.single().exchanges.single().result.interrupted)
            "legacy-effect" -> {
                check(child.steps.single().toolCallIds == listOf("old-call"))
                check(child.steps.single().exchanges.isEmpty())
            }
            else -> {
                check(child.pendingApproval?.id == oldApprovalId)
                check(detached.respond(oldApprovalId, ApprovalDecision.Allow()) == AnswerResult.NoLongerPending)
            }
        }
    }
    check(root.resolve("effect").exists() == (scenario in setOf("effect", "legacy-effect")))
}

private suspend fun resume(root: File, scenario: String) {
    val (originalId, childId, _, externalId, oldApprovalId) = root.ids()
    val legacy = scenario in setOf("legacy", "legacy-effect")
    val missing = scenario == "missing-model"
    val removed = scenario == "removed-tool"
    val expired = scenario == "expired-file"
    val effect = scenario == "effect" || scenario == "legacy-effect"
    val revoke = scenario == "revoked-approval"
    val text = if (expired) "Select the notes again" else "Continued"
    var modelStarts = 0
    var invocations = 0
    val model = ToolModelClient { request, emit ->
        if (request.instruction == "follow-up") {
            check(request.conversation.map { it.taskId } == listOf(originalId, childId))
        } else if (revoke && request.history.isEmpty()) {
            emit(ModelOutput.Call(ToolCall("old-call", tool, """{"id":"$externalId"}""")))
            return@ToolModelClient TokenUsage(1, 2)
        } else {
            check(!legacy && !missing && request.conversation.single().taskId == originalId)
            val exchange = request.history.single()
            check(exchange.call.id == "old-call")
            when {
                effect -> check(exchange.result.interrupted)
                removed -> check(exchange.result.error == "Tool not found")
                expired -> check(exchange.result.error == "File needs reselection")
                else -> check(exchange.result.value == JsonPrimitive("external notes"))
            }
        }
        emit(ModelOutput.Text(text))
        TokenUsage(1, 2)
    }
    val inquiry = Inquiry(mapOf((if (missing) "replacement" else "local") to {
        modelStarts++
        model
    }), root.resolve("records"))
    val approvalPolicy = if (revoke) rememberedApproval else Approval.Required("Read notes")
    if (!removed) inquiry.tools.register(tool, "Read notes", schema, approvalPolicy) { args ->
        invocations++
        check(args.getValue("id").jsonPrimitive.content == externalId)
        JsonPrimitive(inquiry.tools.files().read(externalId))
    }
    val oldTrace = checkNotNull(inquiry.traces.get(childId))
    if (revoke) {
        check(inquiry.authorizations.list().single().id == oldApprovalId)
        check(inquiry.authorizations.revoke(oldApprovalId))
    }
    if (expired) {
        check(root.resolve("notes.txt").delete())
        check(inquiry.conversations.files(originalId).openRead(externalId) == FileReadResult.NeedsReselection)
    }
    if (scenario == "no-trace") check(inquiry.traces.delete(childId))
    if (scenario == "trace-write-fails") {
        val traces = root.resolve("records/traces")
        // Keep the old Trace readable, but block its atomic save on the temporary path.
        val blocker = traces.resolve("$childId.tmp")
        check(blocker.mkdir())
        blocker.resolve("blocker").writeText("Keep the temporary path unavailable")
    }
    val task = checkNotNull(inquiry.resume(childId))
    val asksApproval = !legacy && !missing && !removed && !effect
    if (asksApproval) {
        val fresh = task.approval()
        check(fresh.id != oldApprovalId && fresh.toolCallId == "old-call")
        check(invocations == 0)
        check(task.respond(oldApprovalId, ApprovalDecision.Allow()) == AnswerResult.NoLongerPending)
        check(task.respond(fresh.id, ApprovalDecision.Allow()) == AnswerResult.Applied)
    }
    val result = task.awaitResult()
    if (legacy || missing) {
        val reason = if (legacy) TaskResult.Failed.Reason.RecoveryUnavailable else TaskResult.Failed.Reason.ModelClientMissing
        check(result == TaskResult.Failed(reason))
        if (!effect) check(inquiry.record(childId)?.pendingApproval?.id == oldApprovalId)
        check(modelStarts == 0)
    } else {
        check(result is TaskResult.Completed && result.text == text) { "Unexpected Task result: $result" }
        check(modelStarts == 1)
    }
    check(invocations == if (asksApproval) 1 else 0)
    check(root.resolve("effect").exists() == effect)

    val resumedTrace = inquiry.traces.get(childId)
    when {
        scenario == "no-trace" -> check(resumedTrace == null)
        scenario == "trace-write-fails" -> check(resumedTrace?.incomplete == true)
        else -> {
            check(resumedTrace?.taskId == oldTrace.taskId)
            check(oldTrace.spans.filter { it.status == SpanStatus.Succeeded }.all { it in resumedTrace!!.spans })
        }
    }
    if (scenario == "approval") {
        val followUp = inquiry.follow(childId, "follow-up")
        check(followUp.awaitResult() is TaskResult.Completed)
        check(followUp.conversationId == originalId)
        check(inquiry.traces.get(followUp.id)?.taskId == followUp.id && followUp.id != childId)
        root.resolve("follow-up").writeText(followUp.id)
    }
}

private suspend fun verify(root: File, scenario: String) {
    val (originalId, childId, managedId, _, oldApprovalId) = root.ids()
    val inquiry = passive(root)
    val child = checkNotNull(inquiry.record(childId))
    check(child.result != null && inquiry.resume(childId) == null)
    check(child.previousTaskId == originalId && child.conversationId == originalId)
    check(inquiry.conversations.files(originalId).read(managedId) == "managed notes")
    if (scenario == "legacy" || scenario == "missing-model") {
        check(child.pendingApproval?.id == oldApprovalId)
    }
    if (scenario == "legacy-effect") check(child.steps.single().toolCallIds == listOf("old-call"))
    if (scenario == "revoked-approval") check(inquiry.authorizations.list().isEmpty())
    if (scenario == "approval") {
        val followUp = checkNotNull(inquiry.record(root.resolve("follow-up").readText()))
        check(followUp.previousTaskId == childId && followUp.conversationId == originalId)
    }
}

private fun passive(root: File) = Inquiry(mapOf("local" to {
    error("Reopening the store started a model")
}), root.resolve("records"))

private fun File.ids() = resolve("ids").readLines()

private suspend fun ConversationFiles.read(id: String): String = when (val result = openRead(id)) {
    is FileReadResult.Opened -> result.stream.bufferedReader().use { it.readText() }
    FileReadResult.NeedsReselection -> throw ToolFailure("File needs reselection")
    FileReadResult.Unavailable -> throw ToolFailure("File unavailable")
}
