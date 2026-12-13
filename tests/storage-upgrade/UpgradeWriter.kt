import io.github.inquirydev.*
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking

fun main(args: Array<String>): Unit = runBlocking {
    val root = File(args[0])
    val scenario = args[1]
    val effect = scenario == "effect" || scenario == "legacy-effect"
    val revoke = scenario == "revoked-approval"
    val started = CompletableDeferred<Unit>()
    val model = ToolModelClient { request, emit ->
        if (request.instruction == "original notes") {
            if (revoke && request.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("setup-call", tool, """{"id":"setup"}""")))
            } else emit(ModelOutput.Text("Older SDK notes"))
        } else {
            check(request.conversation.size == 1)
            emit(ModelOutput.Call(ToolCall("old-call", tool, """{"id":"${request.instruction}"}""")))
            if (revoke) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        TokenUsage(1, 2)
    }
    val inquiry = Inquiry(mapOf("local" to { model }), root.resolve("records"))
    if (revoke) {
        inquiry.tools.register(tool, "Read notes", schema, rememberedApproval) { null }
    } else {
        inquiry.tools.register(tool, "Read notes", schema, if (effect) Approval.None else Approval.Required) {
            check(root.resolve("effect").createNewFile())
            started.complete(Unit)
            awaitCancellation()
        }
    }
    val original = inquiry.submit(TaskRequest("original notes", "local"))
    if (revoke) {
        check(original.respond(original.approval().id, ApprovalDecision.Allow(ApprovalScope.Always)) == AnswerResult.Applied)
    }
    check(original.awaitResult() is TaskResult.Completed)
    val files = inquiry.conversations.files(original.conversationId)
    val managed = files.create("managed.txt", mime) { it.write("managed notes".toByteArray()) }
    val source = root.resolve("notes.txt").apply { writeText("external notes") }
    val external = files.register(source, mime)
    val child = inquiry.follow(original.id, external.id)
    val waiting = if (effect || revoke) {
        started.await()
        if (revoke) inquiry.authorizations.list().single().id else "-"
    } else child.approval().id
    root.resolve("ids").writeText(listOf(original.id, child.id, managed.id, external.id, waiting).joinToString("\n"))
    println("ready")
    awaitCancellation()
}
