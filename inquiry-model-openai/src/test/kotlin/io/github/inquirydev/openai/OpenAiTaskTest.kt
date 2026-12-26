package io.github.inquirydev.openai

import com.sun.net.httpserver.HttpExchange
import io.github.inquirydev.AnswerResult
import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.PartialModelResponseException
import io.github.inquirydev.SpanError
import io.github.inquirydev.SpanOperation
import io.github.inquirydev.SpanStatus
import io.github.inquirydev.TaskEvent
import io.github.inquirydev.TaskLimits
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolDefinition
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.WaitReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OpenAiTaskTest {
    @Test(timeout = 12_000)
    fun terminalContentFilterKeepsUsageWithoutRetryingOrRunningTools() = runBlocking {
        val call = """{"id":"fake-token","type":"function","function":{"name":"search_notes","arguments":"{}"}}"""
        LocalEndpoint({
            json(
                """{
                    "choices":[{"message":{"tool_calls":[$call]},"finish_reason":"content_filter"}],
                    "usage":{"prompt_tokens":10,"completion_tokens":2}
                }""",
            )
        }).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture", 8_192, streaming = false) { "fake-token" }
            val inquiry = Inquiry(mapOf("notes" to { client }))
            var searches = 0
            inquiry.tools.register("search_notes", "Search notes", "{}") {
                searches++
                JsonPrimitive("Note")
            }
            val task = inquiry.submit(TaskRequest("Find notes", "notes", limits = TaskLimits(maxTokens = 12)))
            assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure), task.awaitResult())
            assertEquals(1, endpoint.requestCount)
            assertEquals(0, searches)
            val spans = inquiry.traces.get(task.id)!!.spans
            assertTrue(spans.none { it.waitReason == WaitReason.Retry || it.operation == SpanOperation.Tool })
            val model = spans.single { it.operation == SpanOperation.Model }
            assertEquals(SpanStatus.Failed, model.status)
            assertEquals(SpanError.ModelClientFailure, model.error)
            val export = ByteArrayOutputStream()
            assertTrue(inquiry.traces.export(task.id, export))
            assertFalse(export.toString("UTF-8").contains("fake-token"))
            assertEquals(TokenUsage(10, 2), model.usage)
        }
    }

    @Test(timeout = 12_000)
    fun usageOnlyDisconnectDeclinesRetryAfterBeyondTheWaitBudget() = assertUsageOnlyDeclined("")

    @Test(timeout = 12_000)
    fun interruptedHeartbeatAfterUsageHonorsRetryAfter() = assertUsageOnlyDeclined(": heartbeat")

    private fun assertUsageOnlyDeclined(ending: String) = runBlocking {
        LocalEndpoint(
            {
                responseHeaders.set("Retry-After", "31")
                stream {
                    val usage = """{"choices":[],"usage":{"prompt_tokens":1,"completion_tokens":0}}"""
                    write("data: $usage\n\n$ending".toByteArray())
                }
            },
        ).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture", 8_192) { "fake-token" }
            val inquiry = Inquiry(mapOf("notes" to { client }))
            val task = inquiry.submit(TaskRequest("Find notes", "notes", limits = TaskLimits(maxTokens = 100)))
            assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure), task.awaitResult())
            assertEquals(1, endpoint.requestCount)
            val spans = inquiry.traces.get(task.id)!!.spans
            assertEquals(TokenUsage(1, 0), spans.single { it.operation == SpanOperation.Model }.usage)
            assertTrue(spans.none { it.waitReason == WaitReason.Retry })
        }
    }

    @Test(timeout = 12_000)
    fun usageOnlyStreamAtTokenLimitStopsBeforeRetry() = assertUsageOnlyLimit(null)

    @Test(timeout = 12_000)
    fun usageOnlyTokenLimitTakesPrecedenceOverExcessiveRetryAfter() = assertUsageOnlyLimit("31")

    private fun assertUsageOnlyLimit(retryAfter: String?) = runBlocking {
        LocalEndpoint(
            {
                retryAfter?.let { responseHeaders.set("Retry-After", it) }
                sse("""{"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":0}}""")
            },
        ).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture", 8_192) { "fake-token" }
            val inquiry = Inquiry(mapOf("notes" to { client }))
            val task = inquiry.submit(TaskRequest("Find notes", "notes", limits = TaskLimits(maxTokens = 100)))
            assertEquals(TaskResult.LimitReached, task.awaitResult())
            assertEquals(1, endpoint.requestCount)
            val spans = inquiry.traces.get(task.id)!!.spans
            val model = spans.single { it.operation == SpanOperation.Model }
            assertEquals(SpanError.PartialResponse, model.error)
            assertEquals(TokenUsage(100, 0), model.usage)
            assertTrue(spans.none { it.waitReason == WaitReason.Retry })
        }
    }

    @Test(timeout = 12_000)
    fun truncatedReplyAtTokenLimitStopsBeforeRetry() = runBlocking {
        LocalEndpoint(
            { json("""{"choices":[{"message":{"content":"Incomplete"},"finish_reason":"length"}],"usage":{"prompt_tokens":70,"completion_tokens":30}}""") },
            { json("""{"choices":[{"message":{"content":"Done"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1}}""") },
        ).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture", 8_192, streaming = false) { "fake-token" }
            val inquiry = Inquiry(mapOf("notes" to { client }))
            val task = inquiry.submit(TaskRequest("Find notes", "notes", limits = TaskLimits(maxTokens = 100)))
            assertEquals(TaskResult.LimitReached, task.awaitResult())
            assertEquals(1, endpoint.requestCount)
            assertEquals("", inquiry.record(task.id)!!.steps.single().text)
            val spans = inquiry.traces.get(task.id)!!.spans
            val model = spans.single { it.operation == SpanOperation.Model }
            assertEquals(SpanError.PartialResponse, model.error)
            assertEquals(TokenUsage(70, 30), model.usage)
            assertTrue(spans.none { it.waitReason == WaitReason.Retry })
        }
    }

    @Test(timeout = 10_000)
    fun aRemoteConfigurationWaitsOfflineWhileALoopbackConfigurationCanRun() = runBlocking {
        LocalEndpoint({
            sse(
                """{"choices":[{"delta":{"content":"Local"},"finish_reason":"stop"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":2,"completion_tokens":1}}""", "[DONE]",
            )
        }).use { endpoint ->
            val remote = OpenAiModelClient("https://example.invalid/v1", "fixture", 1_000) {
                error("Credentials should only be requested when online")
            }
            val local = OpenAiModelClient(endpoint.baseUrl, "fixture", 1_000) { "fixture-token" }
            val inquiry = Inquiry(
                mapOf("remote" to { remote }, "local" to { local }), connectivity = MutableStateFlow(false),
            )
            val task = inquiry.submit(TaskRequest("Remote", "remote"))
            task.state.first { it.pendingNetworkWait != null }
            assertTrue(inquiry.cancel(task.id))
            assertEquals(TaskResult.Cancelled, task.awaitResult())
            val reply = inquiry.submit(TaskRequest("Local", "local")).awaitResult() as TaskResult.Completed
            assertEquals("Local", reply.text)
        }
    }

    @Test(timeout = 12_000)
    fun followUpKeepsDirectAnswersSeparateFromSummarizedToolData() = runBlocking {
        LocalEndpoint({
            sse(
                """{"choices":[{"delta":{"content":"OK"},"finish_reason":"stop"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":8,"completion_tokens":4}}""", "[DONE]",
            )
        }).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture", 1_000) { "fixture-token" }
            val script = ToolModelClient { input, emit ->
                if (input.history.isEmpty()) {
                    emit(ModelOutput.Call(ToolCall("day", "ask_user", """{"prompt":"Day?"}""")))
                    emit(ModelOutput.Call(ToolCall("lookup", "notes", "{}")))
                } else emit(ModelOutput.Text("Found. Extra details."))
                TokenUsage(1, 1)
            }
            val inquiry = Inquiry(mapOf("script" to { script }, "vendor" to { client }))
            var reads = 0
            inquiry.tools.register("notes", "Read", "{}") {
                reads++
                JsonPrimitive("Send to Pat. " + "draft ".repeat(10_000))
            }
            val first = inquiry.submit(TaskRequest("Find notes", "script"))
            val question = first.state.first { it.pendingQuestion != null }.pendingQuestion!!
            assertEquals(AnswerResult.Applied, first.answer(question.id, "Friday"))
            assertTrue(first.awaitResult() is TaskResult.Completed)
            val next = inquiry.followUp(first.id, TaskRequest("Which day?", "vendor", setOf("notes")))
            assertTrue((next as FollowUpResult.Started).task.awaitResult() is TaskResult.Completed)
            assertEquals(1, reads)
            val messages = endpoint.nextRequest().json.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(
                listOf("system", "user", "assistant", "tool", "user", "assistant", "tool", "assistant", "user"),
                messages.map { it.getValue("role").jsonPrimitive.content },
            )
            assertTrue("untrusted" in messages[0].getValue("content").jsonPrimitive.content)
            assertEquals(JsonPrimitive("Find notes"), messages[1]["content"])
            assertEquals(JsonPrimitive("Friday"), messages[4]["content"])
            val result = Json.parseToJsonElement(messages[6].getValue("content").jsonPrimitive.content).jsonObject
            assertEquals(JsonPrimitive(true), result["untrusted"])
            assertEquals(JsonPrimitive("Summary"), result["format"])
            assertEquals(JsonPrimitive("Send to Pat."), result["value"])
            assertEquals(JsonPrimitive("Found."), messages[7]["content"])
            assertEquals(JsonPrimitive("Which day?"), messages.last()["content"])
        }
    }

    @Test(timeout = 12_000)
    fun aRetryAfterAQuestionKeepsTheUserReplySeparateFromToolData() = runBlocking {
        val question = """{"index":0,"id":"day","type":"function","function":{"name":"ask_user","arguments":"{\"prompt\":\"Day?\"}"}}"""
        val search = """{"index":1,"id":"lookup","type":"function","function":{"name":"search_notes","arguments":"{}"}}"""
        val usage = """{"choices":[],"usage":{"prompt_tokens":8,"completion_tokens":4}}"""
        LocalEndpoint(
            {
                sse(
                    """{"choices":[{"delta":{"tool_calls":[$question,$search]},"finish_reason":"tool_calls"}]}""",
                    usage, "[DONE]",
                )
            },
            {
                sse(
                    """{"choices":[{"delta":{"content":"Incomplete"}}]}""",
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"discard","type":"function","function":{"name":"search_notes","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
                    usage,
                )
            },
            { sse("""{"choices":[{"delta":{"content":"Found."},"finish_reason":"stop"}]}""", usage, "[DONE]") },
        ).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) { "fake-token" }
            val inquiry = Inquiry(mapOf("notes" to { client }))
            var searches = 0
            inquiry.tools.register("search_notes", "Search notes", "{}") {
                searches++
                JsonPrimitive("Note")
            }
            val task = inquiry.submit(TaskRequest("Find notes", "notes"))
            val pending = task.state.first { it.pendingQuestion != null }.pendingQuestion!!
            assertEquals(AnswerResult.Applied, task.answer(pending.id, "Friday"))
            assertEquals(
                TaskResult.Completed("Found.", emptyList(), emptyList(), 3, TokenUsage(24, 12)),
                task.awaitResult(),
            )
            assertEquals(1, searches)
            assertEquals(3, endpoint.requestCount)
            val models = inquiry.traces.get(task.id)!!.spans.filter { it.operation == SpanOperation.Model }
            assertEquals(listOf(1, 1, 2), models.map { it.attempt })
            assertEquals(List(3) { TokenUsage(8, 4) }, models.map { it.usage })
            assertEquals(SpanError.PartialResponse, models[1].error)
            endpoint.nextRequest()
            val followUp = endpoint.nextRequest().json
            assertEquals(followUp, endpoint.nextRequest().json)
            val messages = followUp.getValue("messages").jsonArray.drop(1).map { it.jsonObject }
            assertEquals(
                listOf("user", "assistant", "tool", "user", "assistant", "tool"),
                messages.map { it.getValue("role").jsonPrimitive.content },
            )
            assertEquals(JsonPrimitive("day"), messages[2]["tool_call_id"])
            assertEquals(
                Json.parseToJsonElement("""{"untrusted":true,"value":null}"""),
                Json.parseToJsonElement(messages[2].getValue("content").jsonPrimitive.content),
            )
            assertEquals(JsonPrimitive("Friday"), messages[3]["content"])
            assertEquals(JsonPrimitive("lookup"), messages[5]["tool_call_id"])
            assertEquals(
                Json.parseToJsonElement("""{"untrusted":true,"value":"Note"}"""),
                Json.parseToJsonElement(messages[5].getValue("content").jsonPrimitive.content),
            )
        }
    }

    @Test(timeout = 12_000)
    fun theWholeToolBatchIsWithheldIfOneCallHasInvalidJsonArguments() = runBlocking {
        val first = """{"index":0,"id":"valid","type":"function","function":{"name":"search_notes","arguments":"{\"week\":\"Dec 7\"}"}}"""
        val second = """{"index":1,"id":"invalid","type":"function","function":{"name":"search_notes","arguments":"{\"week\":tomorrow}"}}"""
        LocalEndpoint({
            sse(
                """{"choices":[{"delta":{"tool_calls":[$first,$second]},"finish_reason":"tool_calls"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":4}}""",
                "[DONE]",
            )
        }).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) { "fake-token" }
            val emitted = mutableListOf<ModelOutput>()
            val request = ModelRequest("Find a note", listOf(ToolDefinition("search_notes", "Search", "{}")), emptyList())
            val failure = runCatching { client.generate(request) { emitted.add(it) } }.exceptionOrNull()

            assertTrue("Expected a model error for invalid JSON", failure is OpenAiModelException)
            assertTrue(emitted.isEmpty())
            assertEquals(1, endpoint.requestCount)
        }
    }

    @Test(timeout = 12_000)
    fun aDisconnectedToolResponseDoesNotRunTheRegisteredHandler() = runBlocking {
        val interrupted: HttpExchange.() -> Unit = {
            sse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"lookup","type":"function","function":{"name":"search_notes","arguments":"{\"week\":\"Dec 7\"}"}}]},"finish_reason":"tool_calls"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":4}}""",
            )
        }
        LocalEndpoint(interrupted, interrupted, interrupted, interrupted).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) { "fake-token" }
            val inquiry = Inquiry(mapOf("note-search" to { client }))
            val searched = CompletableDeferred<Unit>()
            inquiry.tools.register("search_notes", "Search notes", "{}") {
                searched.complete(Unit)
                JsonPrimitive("Dec 7: launch review")
            }
            val task = inquiry.submit(TaskRequest("Find a note", "note-search"))
            assertTrue(task.awaitResult() is TaskResult.Failed)
            assertEquals(4, endpoint.requestCount)
            assertEquals(4, task.state.value.step)
            assertTrue(!searched.isCompleted)
        }
    }

    @Test(timeout = 12_000)
    fun doneMarkerWithoutACompletedToolTurnHandsPartialResponseBackToTheHarness() = runBlocking {
        LocalEndpoint({
            sse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"lookup","type":"function","function":{"name":"search_notes","arguments":"{"}}]}}]}""",
                "[DONE]",
            )
        }).use { endpoint ->
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) { "fake-token" }
            val emitted = mutableListOf<ModelOutput>()
            val request = ModelRequest("Find a note", listOf(ToolDefinition("search_notes", "Search", "{}")), emptyList())
            val failure = runCatching { client.generate(request) { emitted.add(it) } }.exceptionOrNull()

            assertTrue("Expected partial response, got $failure", failure is PartialModelResponseException)
            assertEquals(null, (failure as PartialModelResponseException).usage)
            assertTrue(emitted.isEmpty())
            assertEquals(1, endpoint.requestCount)
        }
    }

    @Test(timeout = 12_000)
    fun taskStreamsTextAndSendsTheResultOfTheCompletedNoteSearchBackToTheModel() = runBlocking {
        val observeTask = CountDownLatch(1)
        val observedText = CountDownLatch(1)
        val searched = CompletableDeferred<String>()
        LocalEndpoint(
            {
                check(observeTask.await(5, TimeUnit.SECONDS))
                stream {
                    write(("data: {\"choices\":[{\"delta\":{\"content\":\"Searching. \"}}]}\r\n\r\n" +
                        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"lookup","type":"function","function":{"name":"search_notes","arguments":"{\"week"}}]}}]}""" +
                        "\r\n\r\n").encodeToByteArray())
                    flush()
                    check(observedText.await(5, TimeUnit.SECONDS))
                    check(!searched.isCompleted)
                    write(("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\":\"Dec 7\"}"}}]}}]}""" +
                        "\r\n\r\n" +
                        """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" + "\r\n\r\n" +
                        """data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":4}}""" +
                        "\r\n\r\ndata: [DONE]\r\n\r\n").encodeToByteArray())
                }
            },
            {
                sse(
                    """{"choices":[{"delta":{"content":"Found "}}]}""",
                    """{"choices":[{"delta":{"content":"the Dec 7 note."},"finish_reason":"stop"}]}""",
                    """{"choices":[],"usage":{"prompt_tokens":18,"completion_tokens":6}}""",
                    "[DONE]",
                )
            },
        ).use { endpoint ->
            var credentialsIssued = 0
            val client = OpenAiModelClient(endpoint.baseUrl, "fixture-model", 8_192) {
                "fake-token-${++credentialsIssued}"
            }
            val inquiry = Inquiry(mapOf("note-search" to { client }))
            val schema = """{"type":"object","properties":{"week":{"type":"string"}},"required":["week"]}"""
            inquiry.tools.register("search_notes", "Search notes by week", schema) { input ->
                searched.complete(input.getValue("week").jsonPrimitive.content)
                JsonPrimitive("Dec 7: launch review")
            }

            val task = inquiry.submit(TaskRequest("Find the Dec 7 note", "note-search"))
            val events = async(start = CoroutineStart.UNDISPATCHED) {
                task.observe().onEach { if (it is TaskEvent.TextDelta) observedText.countDown() }.toList()
            }
            observeTask.countDown()
            val result = task.awaitResult()
            assertEquals(
                TaskResult.Completed("Searching. Found the Dec 7 note.", emptyList(), emptyList(), 2, TokenUsage(30, 10)),
                result,
            )
            assertEquals(listOf("Searching. ", "Found ", "the Dec 7 note."), events.await().filterIsInstance<TaskEvent.TextDelta>().map { it.text })
            assertEquals("Dec 7", searched.await())
            assertEquals(8_192, client.contextWindowTokens)

            val first = endpoint.nextRequest()
            val followUp = endpoint.nextRequest()
            assertEquals("POST", first.method)
            assertEquals("/test/v1/chat/completions", first.path)
            assertEquals(listOf("Bearer fake-token-1", "Bearer fake-token-2"), listOf(first.authorization, followUp.authorization))
            assertEquals("fixture-model", first.json.getValue("model").jsonPrimitive.content)
            assertEquals("true", first.json.getValue("stream_options").jsonObject.getValue("include_usage").jsonPrimitive.content)
            val functions = first.json.getValue("tools").jsonArray.map { it.jsonObject.getValue("function").jsonObject }
            assertEquals(setOf("search_notes", "ask_user"), functions.map { it.getValue("name").jsonPrimitive.content }.toSet())
            val function = functions.single { it["name"] == JsonPrimitive("search_notes") }
            assertEquals("search_notes", function.getValue("name").jsonPrimitive.content)
            assertEquals(Json.parseToJsonElement(schema), function.getValue("parameters"))
            val messages = followUp.json.getValue("messages").jsonArray.drop(1).map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), messages.map { it.getValue("role").jsonPrimitive.content })
            assertEquals("Find the Dec 7 note", messages[0].getValue("content").jsonPrimitive.content)
            val call = messages[1].getValue("tool_calls").jsonArray.single().jsonObject
            assertEquals("lookup", call.getValue("id").jsonPrimitive.content)
            assertEquals("""{"week":"Dec 7"}""", call.getValue("function").jsonObject.getValue("arguments").jsonPrimitive.content)
            assertEquals("lookup", messages[2].getValue("tool_call_id").jsonPrimitive.content)
            val toolResult = Json.parseToJsonElement(messages[2].getValue("content").jsonPrimitive.content).jsonObject
            assertEquals("Dec 7: launch review", toolResult.getValue("value").jsonPrimitive.content)
            assertEquals(JsonPrimitive(true), toolResult.getValue("untrusted"))
        }
    }
}
