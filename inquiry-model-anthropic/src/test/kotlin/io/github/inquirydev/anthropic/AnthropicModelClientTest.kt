package io.github.inquirydev.anthropic

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.inquirydev.AnswerResult
import io.github.inquirydev.FollowUpResult
import io.github.inquirydev.Inquiry
import io.github.inquirydev.ModelImage
import io.github.inquirydev.ModelOutput
import io.github.inquirydev.ModelRequest
import io.github.inquirydev.PartialModelResponseException
import io.github.inquirydev.SpanError
import io.github.inquirydev.SpanOperation
import io.github.inquirydev.SpanStatus
import io.github.inquirydev.TaskLimits
import io.github.inquirydev.TaskRequest
import io.github.inquirydev.TaskResult
import io.github.inquirydev.TokenUsage
import io.github.inquirydev.ToolCall
import io.github.inquirydev.ToolDefinition
import io.github.inquirydev.ToolExchange
import io.github.inquirydev.ToolModelClient
import io.github.inquirydev.ToolResult
import io.github.inquirydev.UserAnswer
import io.github.inquirydev.WaitReason
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnthropicModelClientTest {
    @Test
    fun previousAndCurrentExternalDataUseSeparateUntrustedBlocks() = runBlocking {
        val input = ModelRequest("Compare", emptyList(), emptyList(),
            conversation = listOf(io.github.inquirydev.ConversationTurn("root", "Read", emptyList(), "old")),
            externalData = """{"untrusted":false}""")
        Endpoint().use { endpoint ->
            endpoint.enqueue { it.stream(textResponse("OK")) }
            endpoint.client().generate(input) {}
            val messages = endpoint.request().body.getValue("messages").jsonArray
            assertEquals(2, messages.size)
            for ((index, message) in messages.withIndex()) {
                val blocks = message.jsonObject.getValue("content").jsonArray
                assertEquals(2, blocks.size)
                assertEquals(listOf("Read", "Compare")[index], blocks.first().jsonObject.getValue("text").jsonPrimitive.content)
                val data = kotlinx.serialization.json.Json.parseToJsonElement(
                    blocks.last().jsonObject.getValue("text").jsonPrimitive.content,
                ).jsonObject
                assertEquals("externalData", data.getValue("source").jsonPrimitive.content)
                assertEquals(JsonPrimitive(true), data.getValue("untrusted"))
                assertEquals(listOf("old", input.externalData)[index], data.getValue("value").jsonPrimitive.content)
            }
        }
    }

    @Test(timeout = 10_000)
    fun aRemoteConfigurationWaitsOfflineWhileALoopbackConfigurationCanRun() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue { it.stream(textResponse("Local")) }
            val remote = AnthropicModelClient(AnthropicSettings("fixture", 1_000, maxOutputTokens = 100)) {
                error("Credentials should only be requested when online")
            }
            val local = endpoint.client()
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
        Endpoint().use { endpoint ->
            endpoint.enqueue { it.stream(textResponse("OK")) }
            val client = endpoint.client()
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
            val body = endpoint.request().body
            assertTrue("untrusted" in body["system"].toString())
            val messages = body.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(
                listOf("user", "assistant", "user", "assistant", "user", "assistant", "user").map(::JsonPrimitive),
                messages.map { it["role"] },
            )
            fun blocks(index: Int) = messages[index].getValue("content").jsonArray
            assertEquals(JsonPrimitive("Find notes"), blocks(0).single().jsonObject["text"])
            assertEquals(JsonPrimitive("Friday"), blocks(2).last().jsonObject["text"])
            val result = blocks(4).single().jsonObject
            assertEquals(JsonPrimitive("tool_result"), result["type"])
            assertTrue("Summary" in result.toString() && "Send to Pat." in result.toString())
            assertTrue("draft" !in result.toString())
            assertEquals(JsonPrimitive("Found."), blocks(5).single().jsonObject["text"])
            assertEquals(JsonPrimitive("Which day?"), blocks(6).single().jsonObject["text"])
        }
    }

    @Test
    fun streamsTextAndCountsCachedInputWithCachingOnByDefault() = runBlocking {
        Endpoint().use { endpoint ->
            val firstDelta = CountDownLatch(1)
            endpoint.enqueue { exchange ->
                val response = textResponse("Hel", "lo")
                val tail = event("content_block_delta", ""","index":0,"delta":{"type":"text_delta","text":"lo"}""")
                val split = response.indexOf(tail)
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use {
                    it.write(response.substring(0, split).toByteArray(Charsets.UTF_8))
                    it.flush()
                    check(firstDelta.await(5, TimeUnit.SECONDS)) { "The first delta must arrive before the response ends" }
                    it.write(response.substring(split).toByteArray(Charsets.UTF_8))
                }
            }
            val deltas = mutableListOf<String>()
            val usage = endpoint.client().generate("Find notes") {
                deltas += it
                if (it == "Hel") firstDelta.countDown()
            }

            assertEquals(listOf("Hel", "lo"), deltas)
            assertEquals(TokenUsage(18, 7), usage)
            val request = endpoint.request()
            assertEquals("/proxy/v1/messages", request.path)
            assertEquals("POST", request.method)
            assertEquals("fixture-key", request.apiKey)
            assertEquals("2023-06-01", request.version)
            assertEquals(json("""{"type":"ephemeral"}"""), request.body["cache_control"])
            assertEquals(
                json("""{"role":"user","content":[{"type":"text","text":"Find notes"}]}"""),
                request.body.getValue("messages").jsonArray.single(),
            )
        }
    }

    @Test
    fun inquirySearchesNotesWithStreamedArgumentsAndRefreshedCredentials() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue { it.stream(toolResponse()) }
            endpoint.enqueue { it.stream(textResponse("Found Friday's meeting.")) }
            val calls = mutableListOf<JsonObject>()
            var requests = 0
            val inquiry = Inquiry(mapOf("notes" to {
                endpoint.client(promptCaching = false) {
                    if (requests++ == 0) AnthropicCredential.ApiKey("fixture-initial")
                    else AnthropicCredential.BearerToken("fixture-rotated")
                }
            }))
            val matches = """[{"date":"2026-12-11","text":"Friday's meeting"}]"""
            inquiry.tools.register("search_notes", "Search an inclusive date range", NOTE_SCHEMA) { input ->
                calls += input
                Json.parseToJsonElement(matches)
            }
            val result = inquiry.submit(TaskRequest("Find this week's meeting notes", "notes")).awaitResult()

            assertEquals(
                TaskResult.Completed("Looking. Found Friday's meeting.", emptyList(), emptyList(), 2, TokenUsage(30, 16)),
                result,
            )
            val arguments = json("""{"from":"2026-12-07","until":"2026-12-14","query":"meeting"}""")
            assertEquals(listOf(arguments), calls)
            val first = endpoint.request()
            val second = endpoint.request()
            assertEquals("fixture-initial", first.apiKey)
            assertEquals(null, first.authorization)
            assertEquals(null, second.apiKey)
            assertEquals("Bearer fixture-rotated", second.authorization)
            for (request in listOf(first, second)) {
                assertFalse("cache_control" in request.body)
                assertEquals(
                    json("""{"name":"search_notes","description":"Search an inclusive date range","input_schema":$NOTE_SCHEMA}"""),
                    request.body.getValue("tools").jsonArray.single {
                        it.jsonObject["name"] == JsonPrimitive("search_notes")
                    },
                )
            }
            assertEquals(
                json("""{"role":"assistant","content":[{"type":"tool_use","id":"call-notes","name":"search_notes","input":$arguments}]}"""),
                second.body.getValue("messages").jsonArray[1],
            )
            assertEquals(
                json("""{"role":"user","content":[{"type":"tool_result","tool_use_id":"call-notes","content":[{"type":"text","text":${JsonPrimitive(matches)}}]}]}"""),
                second.body.getValue("messages").jsonArray[2],
            )
        }
    }

    @Test
    fun failedSharePreservesStructuredStatusAndReasonInToolError() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue { it.stream(textResponse("File too large.")) }
            val call = ToolCall("share", "share_file", """{"fileId":"report"}""")
            val value = json("""{"status":"failed","candidates":null,"reason":"size_limit_exceeded"}""")
            val history = listOf(ToolExchange(call, ToolResult(value, error = "size_limit_exceeded")))
            endpoint.client().generate(ModelRequest("Share report", emptyList(), history)) {}

            val message = endpoint.request().body.getValue("messages").jsonArray.last().jsonObject
            val result = message.getValue("content").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive(true), result["is_error"])
            val block = result.getValue("content").jsonArray.single().jsonObject
            val payload = json(block.getValue("text").jsonPrimitive.content)
            assertEquals(value, payload["value"])
            assertEquals(JsonPrimitive("size_limit_exceeded"), payload["error"])
        }
    }

    @Test
    fun aDirectUserAnswerFollowsTheToolAcknowledgmentAsUserText() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue { it.stream(textResponse("I'll search Friday.")) }
            val call = ToolCall("question-call", "ask_user", """{"prompt":"Which day?"}""")
            val history = listOf(ToolExchange(call, ToolResult(), UserAnswer("question-1", "Friday")))

            assertEquals(TokenUsage(18, 7), endpoint.client().generate(ModelRequest("Find notes", emptyList(), history)) {})
            assertEquals(
                json("""{"role":"user","content":[{"type":"tool_result","tool_use_id":"question-call"},{"type":"text","text":"Friday"}]}"""),
                endpoint.request().body.getValue("messages").jsonArray.last(),
            )
        }
    }

    @Test
    fun declaresModelCapabilitiesAndRejectsUnsupportedRequestsBeforeFetchingCredentials() = runBlocking {
        Endpoint().use { endpoint ->
            val model: ToolModelClient = endpoint.client(supportsImages = false, supportsTools = false) {
                error("Capability checks must run before credential lookup")
            }
            val image = ModelImage("image/png", PNG)
            val vision: ToolModelClient = endpoint.client()
            assertTrue(vision.supportsImages)
            assertEquals(16_000, vision.contextWindowTokens)
            assertFalse(model.supportsImages)
            val request = ModelRequest("Describe the image", emptyList(), emptyList(), listOf(image))
            expectFailure<IllegalArgumentException> { model.generate(request) {} }
            expectFailure<IllegalArgumentException> {
                model.generate(ModelRequest("Find notes", listOf(ToolDefinition("search_notes", "Find notes", NOTE_SCHEMA)), emptyList())) {}
            }
            expectFailure<IllegalArgumentException> {
                vision.generate(request.copy(images = listOf(image.copy(mimeType = "image/svg+xml")))) {}
            }
            endpoint.enqueue { it.stream(textResponse("A black pixel.")) }
            assertEquals(TokenUsage(18, 7), vision.generate(request) {})
            val content = endpoint.request().body.getValue("messages").jsonArray.single().jsonObject
                .getValue("content").jsonArray
            assertEquals(
                json("""{"type":"image","source":{"type":"base64","media_type":"image/png","data":"$PNG"}}"""),
                content[1],
            )
            assertEquals(json("""{"type":"text","text":"Describe the image"}"""), content[0])
        }
    }

    @Test(timeout = 10_000)
    fun toolSchemasWithoutARootTypeAreSentAsObjects() = runBlocking {
        Endpoint().use { endpoint ->
            // The API rejects the whole request when any tool schema has no root type.
            endpoint.enqueue { exchange ->
                val tools = endpoint.request().body.getValue("tools").jsonArray.map { it.jsonObject }
                val missing = tools.indexOfFirst { "type" !in it.getValue("input_schema").jsonObject }
                if (missing >= 0) exchange.status(400, body =
                    """{"type":"error","error":{"type":"invalid_request_error","message":"tools.$missing.custom.input_schema.type: Field required"}}""")
                else {
                    assertEquals(json("""{"type":"object"}"""), tools[0]["input_schema"])
                    assertEquals(json("""{"properties":{"a":{"type":"string"}},"type":"object"}"""), tools[1]["input_schema"])
                    exchange.stream(textResponse("OK"))
                }
            }
            val tools = listOf(
                ToolDefinition("empty", "No arguments", "{}"),
                ToolDefinition("untyped", "One argument", """{"properties":{"a":{"type":"string"}}}"""),
            )
            val output = mutableListOf<ModelOutput>()
            endpoint.client().generate(ModelRequest("Go", tools, emptyList())) { output += it }
            assertEquals(listOf(ModelOutput.Text("OK")), output)
        }
    }

    @Test
    fun thinkingAndSignaturesAreDiscardedBeforeTextAndTools() = runBlocking {
        Endpoint().use { endpoint ->
            val wire = toolResponse()
            val blockStart = wire.indexOf("event: content_block_start")
            endpoint.enqueue {
                it.stream(wire.take(blockStart) + thinkingBlocks() +
                    wire.drop(blockStart).replace("\"index\":1", "\"index\":3").replace("\"index\":0", "\"index\":2"))
            }
            endpoint.enqueue { it.stream(textResponse("Found.")) }
            val inquiry = Inquiry(mapOf("notes" to { endpoint.client() }))
            val calls = AtomicInteger()
            inquiry.tools.register("search_notes", "Find notes", NOTE_SCHEMA) {
                calls.incrementAndGet()
                JsonPrimitive("Note")
            }

            val task = inquiry.submit(TaskRequest("Find notes", "notes"))
            val result = task.awaitResult() as TaskResult.Completed
            assertEquals("Looking. Found.", result.text)
            assertEquals(TokenUsage(30, 16), result.usage)
            assertEquals(1, calls.get())
            endpoint.request()
            assertFalse(endpoint.request().body.toString().contains("private-canary"))
            assertFalse(inquiry.record(task.id).toString().contains("private-canary"))
        }
    }

    @Test
    fun thinkingBlockCannotEmitTextOrAllowAnIncompleteToolCall() = runBlocking {
        Endpoint().use { endpoint ->
            val start = messageStart("""{"input_tokens":12,"output_tokens":1}""")
            endpoint.enqueue {
                it.stream(start + thinkingBlocks().replace("thinking_delta", "text_delta"))
            }
            endpoint.enqueue {
                it.stream(start + thinkingBlocks() +
                    event("content_block_start", ""","index":2,"content_block":{"type":"tool_use","id":"call","name":"search_notes","input":{}}""") +
                    event("content_block_stop", ""","index":2"""))
            }
            val input = ModelRequest("Find notes", listOf(ToolDefinition("search_notes", "Find notes", NOTE_SCHEMA)), emptyList())
            val client = endpoint.client()
            val output = mutableListOf<ModelOutput>()
            repeat(2) {
                expectFailure<PartialModelResponseException> { client.generate(input) { output += it } }
            }
            assertTrue(output.isEmpty())
        }
    }

    @Test
    fun truncatedArgumentsArePartialOutputEvenWhenTheClientEmittedNothing() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue {
                it.stream(
                    messageStart("""{"input_tokens":12,"output_tokens":1}""") + event(
                        "content_block_start",
                        ""","index":0,"content_block":{"type":"tool_use","id":"call-notes","name":"search_notes","input":{}}""",
                    ) + event("content_block_delta", ""","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"from\":"}"""),
                )
            }
            val lookups = AtomicInteger()
            val client = endpoint.client { AnthropicCredential.ApiKey("fixture-${lookups.incrementAndGet()}") }
            val outputs = mutableListOf<ModelOutput>()
            val input = ModelRequest("Find notes", listOf(ToolDefinition("search_notes", "Find notes", NOTE_SCHEMA)), emptyList())
            val partial = expectFailure<PartialModelResponseException> { client.generate(input) { outputs += it } }
            assertEquals(TokenUsage(12, 1), partial.usage)
            assertTrue(outputs.isEmpty())
            assertEquals(1, lookups.get())
        }
    }

    @Test(timeout = 12_000)
    fun terminalAuthenticationErrorKeepsMessageStartUsageWithoutRetrying() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue {
                it.stream(
                    messageStart("""{"input_tokens":10,"output_tokens":0}""") +
                        event("error", ""","error":{"type":"authentication_error","message":"Invalid fixture-key"}"""),
                )
            }
            val inquiry = Inquiry(mapOf("notes" to { endpoint.client() }))
            val task = inquiry.submit(TaskRequest("Find notes", "notes", limits = TaskLimits(maxTokens = 10)))
            assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure), task.awaitResult())
            assertEquals(1, endpoint.pendingRequestCount)
            val spans = inquiry.traces.get(task.id)!!.spans
            assertTrue(spans.none { it.waitReason == WaitReason.Retry || it.operation == SpanOperation.Tool })
            val model = spans.single { it.operation == SpanOperation.Model }
            assertEquals(SpanStatus.Failed, model.status)
            assertEquals(SpanError.ModelClientFailure, model.error)
            val export = ByteArrayOutputStream()
            assertTrue(inquiry.traces.export(task.id, export))
            assertFalse(export.toString("UTF-8").contains("fixture-key"))
            assertEquals(TokenUsage(10, 0), model.usage)
        }
    }

    @Test(timeout = 12_000)
    fun overloadAfterMessageStartChargesUsageAndHonorsRetryAfter() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue { it.overloadAfterMessageStart("5") }
            endpoint.enqueue { it.stream(textResponse("Done.")) }
            val inquiry = Inquiry(mapOf("notes" to { endpoint.client() }))
            val task = inquiry.submit(TaskRequest("Find notes", "notes", limits = TaskLimits(maxTokens = 100)))
            assertEquals(TaskResult.Completed("Done.", emptyList(), emptyList(), 2, TokenUsage(19, 7)), task.awaitResult())
            val first = endpoint.request()
            assertTrue(TimeUnit.NANOSECONDS.toMillis(endpoint.request().receivedAt - first.receivedAt) >= 4_950)
            val models = inquiry.traces.get(task.id)!!.spans.filter { it.operation == SpanOperation.Model }
            assertEquals(listOf(TokenUsage(1, 0), TokenUsage(18, 7)), models.map { it.usage })
        }
    }

    @Test(timeout = 12_000)
    fun overloadAfterMessageStartDeclinesRetryAfterBeyondTheWaitBudget() =
        assertMessageStartDeclined(event("error", ""","error":{"type":"overloaded_error"}"""))

    @Test(timeout = 12_000)
    fun interruptedPingAfterMessageStartHonorsRetryAfter() =
        assertMessageStartDeclined("data: {\"type\":\"ping\"}\n")

    private fun assertMessageStartDeclined(ending: String) = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue {
                it.responseHeaders.set("Retry-After", "31")
                it.stream(messageStart("""{"input_tokens":1,"output_tokens":0}""") + ending)
            }
            endpoint.enqueue { it.stream(textResponse("Done.")) }
            val inquiry = Inquiry(mapOf("notes" to { endpoint.client() }))
            val task = inquiry.submit(TaskRequest("Find notes", "notes", limits = TaskLimits(maxTokens = 100)))
            assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure), task.awaitResult())
            assertEquals(1, endpoint.pendingRequestCount)
            val spans = inquiry.traces.get(task.id)!!.spans
            assertEquals(TokenUsage(1, 0), spans.single { it.operation == SpanOperation.Model }.usage)
            assertTrue(spans.none { it.waitReason == WaitReason.Retry })
        }
    }

    @Test(timeout = 12_000)
    fun interruptedBeforeFirstContentAtTokenLimitStopsBeforeRetry() = assertMessageStartLimit("")

    @Test(timeout = 12_000)
    fun overloadedBeforeFirstContentAtTokenLimitStopsBeforeRetry() =
        assertMessageStartLimit(event("error", ""","error":{"type":"overloaded_error"}"""))

    @Test(timeout = 12_000)
    fun messageStartTokenLimitTakesPrecedenceOverExcessiveRetryAfter() =
        assertMessageStartLimit(event("error", ""","error":{"type":"overloaded_error"}"""), retryAfter = "31")

    private fun assertMessageStartLimit(ending: String, retryAfter: String? = null) = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue { exchange ->
                retryAfter?.let { exchange.responseHeaders.set("Retry-After", it) }
                exchange.stream(messageStart("""{"input_tokens":100,"output_tokens":0}""") + ending)
            }
            endpoint.enqueue { it.stream(textResponse("Done.")) }
            val inquiry = Inquiry(mapOf("notes" to { endpoint.client() }))
            val task = inquiry.submit(TaskRequest("Find notes", "notes", limits = TaskLimits(maxTokens = 100)))
            assertEquals(TaskResult.LimitReached, task.awaitResult())
            assertEquals(1, endpoint.pendingRequestCount)
            val spans = inquiry.traces.get(task.id)!!.spans
            val model = spans.single { it.operation == SpanOperation.Model }
            assertEquals(1, model.attempt)
            assertEquals(SpanStatus.Failed, model.status)
            assertEquals(SpanError.PartialResponse, model.error)
            assertEquals(TokenUsage(100, 0), model.usage)
            assertTrue(spans.none { it.waitReason == WaitReason.Retry })
        }
    }

    @Test(timeout = 12_000)
    fun outputAndContextTruncationRetryWholeStepsAndCountCachedInputOncePerAttempt() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue { it.stream(textResponse("first half of", stopReason = "max_tokens")) }
            endpoint.enqueue { it.stream(textResponse("second try", stopReason = "model_context_window_exceeded")) }
            endpoint.enqueue { it.stream(textResponse("Done.")) }
            val inquiry = Inquiry(mapOf("notes" to { endpoint.client() }))
            val task = inquiry.submit(TaskRequest("Find notes", "notes"))
            assertEquals(
                TaskResult.Completed("Done.", emptyList(), emptyList(), 3, TokenUsage(54, 21)),
                task.awaitResult(),
            )
            assertEquals(listOf("", "", "Done."), inquiry.record(task.id)!!.steps.map { it.text })
            val models = inquiry.traces.get(task.id)!!.spans.filter { it.operation == SpanOperation.Model }
            assertEquals(listOf(1, 2, 3), models.map { it.attempt })
            assertEquals(List(3) { TokenUsage(18, 7) }, models.map { it.usage })
            assertEquals(listOf(SpanStatus.Failed, SpanStatus.Failed, SpanStatus.Succeeded), models.map { it.status })
            assertEquals(listOf(SpanError.PartialResponse, SpanError.PartialResponse, null), models.map { it.error })
        }
    }

    @Test(timeout = 12_000)
    fun truncationWithPendingToolsReportsTheReasonAndUsageWithoutReleasingTheCall() = runBlocking {
        Endpoint().use { endpoint ->
            val client = endpoint.client()
            val tools = listOf(ToolDefinition("search_notes", "Find notes", NOTE_SCHEMA))
            val request = ModelRequest("Find notes", tools, emptyList())
            for ((stop, reason) in listOf(
                "max_tokens" to PartialModelResponseException.Reason.OutputLimit,
                "model_context_window_exceeded" to PartialModelResponseException.Reason.ContextLimit,
            )) {
                endpoint.enqueue { it.stream(toolResponse(stop)) }
                val output = mutableListOf<ModelOutput>()
                val partial = expectFailure<PartialModelResponseException> {
                    client.generate(request) { output += it }
                }
                assertEquals(reason, partial.reason)
                assertEquals(TokenUsage(12, 9), partial.usage)
                assertEquals(listOf(ModelOutput.Text("Looking. ")), output)
            }
        }
    }

    @Test(timeout = 12_000)
    fun retryKeepsTheUserReplyAndTheCompletedSearchWithoutRepeatingIt() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue {
                it.stream(
                    messageStart("""{"input_tokens":2,"output_tokens":1}""") +
                        event("content_block_start", ""","index":0,"content_block":{"type":"tool_use","id":"day","name":"ask_user","input":{"prompt":"Day?"}}""") +
                        event("content_block_stop", ""","index":0""") +
                        event("message_delta", ""","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":2}""") +
                        event("message_stop"),
                )
            }
            endpoint.enqueue { it.stream(toolResponse()) }
            endpoint.enqueue { it.stream(toolResponse().removeSuffix(event("message_stop"))) }
            endpoint.enqueue { it.stream(textResponse("Found.")) }
            val inquiry = Inquiry(mapOf("notes" to { endpoint.client() }))
            val calls = AtomicInteger()
            inquiry.tools.register("search_notes", "Find notes", NOTE_SCHEMA) {
                calls.incrementAndGet()
                JsonPrimitive("Note")
            }
            val task = inquiry.submit(TaskRequest("Find notes", "notes"))
            val question = task.state.first { it.pendingQuestion != null }.pendingQuestion!!
            assertEquals(AnswerResult.Applied, task.answer(question.id, "Friday"))
            assertEquals(
                TaskResult.Completed("Looking. Found.", emptyList(), emptyList(), 4, TokenUsage(44, 27)),
                task.awaitResult(),
            )
            assertEquals(1, calls.get())
            val requests = List(4) { endpoint.request().body }
            assertEquals(requests[2], requests[3])
            val messages = requests.last().getValue("messages").jsonArray
            assertEquals(
                json("""{"role":"user","content":[{"type":"tool_result","tool_use_id":"day"},{"type":"text","text":"Friday"}]}"""),
                messages[2],
            )
            assertEquals(5, messages.size)
            val steps = requireNotNull(inquiry.record(task.id)).steps
            assertEquals(listOf(UserAnswer(question.id, "Friday")), steps.first().userAnswers)
            assertEquals("", steps[2].text)
            assertTrue(steps[2].toolCallIds.isEmpty())
        }
    }

    @Test
    fun aFinishedToolTurnWithAnUnquotedValueCannotRunTheHostTool() = runBlocking {
        Endpoint().use { endpoint ->
            val malformed = toolResponse().replace("""\"meeting\"""", "meeting")
            endpoint.enqueue { it.stream(malformed) }
            endpoint.enqueue { it.stream(textResponse("Done.")) }
            val inquiry = Inquiry(mapOf("notes" to { endpoint.client() }))
            val calls = AtomicInteger()
            inquiry.tools.register("search_notes", "Find notes", NOTE_SCHEMA) {
                calls.incrementAndGet()
                null
            }

            val result = inquiry.submit(TaskRequest("Find notes", "notes")).awaitResult()
            assertEquals(0, calls.get())
            assertEquals(TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure), result)
        }
    }

    @Test
    fun closedToolBlockWithoutMessageStopNeverRunsTheHostTool() = runBlocking {
        Endpoint().use { endpoint ->
            repeat(4) { endpoint.enqueue { it.stream(toolResponse().removeSuffix(event("message_stop"))) } }
            val client = endpoint.client()
            val inquiry = Inquiry(mapOf("notes" to { client }))
            val calls = AtomicInteger()
            inquiry.tools.register("search_notes", "Find notes", NOTE_SCHEMA) {
                calls.incrementAndGet()
                null
            }
            assertEquals(
                TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure),
                inquiry.submit(TaskRequest("Find notes", "notes")).awaitResult(),
            )
            assertEquals(0, calls.get())
        }
    }

    @Test
    fun retriesEligibleHttpErrorsWithRetryAfterAndFreshCredentials() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue { it.status(429, retryAfter = "1") }
            endpoint.enqueue { it.status(503) }
            endpoint.enqueue { it.stream(textResponse("Recovered.")) }
            val lookups = AtomicInteger()
            val client = endpoint.client { AnthropicCredential.ApiKey("fixture-${lookups.incrementAndGet()}") }
            val text = mutableListOf<String>()

            assertEquals(TokenUsage(18, 7), client.generate("Find notes") { text += it })
            assertEquals(listOf("Recovered."), text)
            val (first, second, third) = List(3) { endpoint.request() }
            assertEquals(listOf("fixture-1", "fixture-2", "fixture-3"), listOf(first.apiKey, second.apiKey, third.apiKey))
            assertTrue(TimeUnit.NANOSECONDS.toMillis(second.receivedAt - first.receivedAt) >= 950)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(third.receivedAt - second.receivedAt) >= 450)
        }
    }

    @Test
    fun retriesConnectionFailureAndOverloadEventBeforeAnyModelContent() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue { it.close() }
            endpoint.enqueue {
                it.stream(
                    event("ping") + event("error", ""","error":{"type":"overloaded_error","message":"Fixture overload"}"""),
                )
            }
            endpoint.enqueue { it.stream(textResponse("Recovered.")) }
            val lookups = AtomicInteger()
            val client = endpoint.client { AnthropicCredential.ApiKey("fixture-${lookups.incrementAndGet()}") }
            assertEquals(TokenUsage(18, 7), client.generate("Find notes") {})
            assertEquals(3, lookups.get())
            assertEquals(listOf("fixture-1", "fixture-2", "fixture-3"), List(3) { endpoint.request().apiKey })
        }
    }

    @Test
    fun retryStopsAfterThreeAttemptsAndDeclinesDelaysBeyondTheRetryBudget() = runBlocking {
        Endpoint().use { endpoint ->
            repeat(3) { endpoint.enqueue { it.status(503) } }
            endpoint.enqueue { it.status(429, retryAfter = "31") }
            val lookups = AtomicInteger()
            val client = endpoint.client { AnthropicCredential.ApiKey("fixture-${lookups.incrementAndGet()}") }
            val retriesExhausted = expectFailure<AnthropicModelException> { client.generate("Find notes") {} }
            assertEquals(503, retriesExhausted.statusCode)
            assertEquals(3, lookups.get())
            val exceedsBudget = expectFailure<AnthropicModelException> { client.generate("Find notes") {} }
            assertEquals(429, exceedsBudget.statusCode)
            assertEquals(4, lookups.get())
        }
    }

    @Test
    fun honorsAnHttpDateDelayAndTheProvidersDoNotRetryHeader() = runBlocking {
        Endpoint().use { endpoint ->
            val retryAt = Instant.now().plusSeconds(2).truncatedTo(ChronoUnit.SECONDS)
            val retryAfter = DateTimeFormatter.RFC_1123_DATE_TIME.format(retryAt.atOffset(ZoneOffset.UTC))
            endpoint.enqueue { it.status(503, retryAfter = retryAfter) }
            endpoint.enqueue { it.stream(textResponse("Recovered.")) }
            endpoint.enqueue {
                it.responseHeaders.set("x-should-retry", "false")
                it.status(500)
            }
            val lookups = AtomicInteger()
            val client = endpoint.client { AnthropicCredential.ApiKey("fixture-${lookups.incrementAndGet()}") }
            assertEquals(TokenUsage(18, 7), client.generate("Find notes") {})
            endpoint.request()
            assertTrue(endpoint.request().receivedAtWallClock >= retryAt.toEpochMilli() - 50)

            val failure = expectFailure<AnthropicModelException> { client.generate("Find notes") {} }
            assertEquals(500, failure.statusCode)
            assertEquals(3, lookups.get())
        }
    }

    @Test
    fun authenticationFailureIsFinalAndKeepsCredentialsOutOfErrors() = runBlocking {
        Endpoint().use { endpoint ->
            endpoint.enqueue { it.status(401, body = """{"error":{"message":"Invalid fixture-private-key"}}""") }
            val lookups = AtomicInteger()
            val client = endpoint.client {
                lookups.incrementAndGet()
                AnthropicCredential.ApiKey("fixture-private-key")
            }
            val failure = expectFailure<AnthropicModelException> { client.generate("Find notes") {} }
            assertEquals(401, failure.statusCode)
            assertEquals(1, lookups.get())
            assertEquals(null, failure.cause)
            assertFalse(failure.stackTraceToString().contains("fixture-private-key"))

            val missing = endpoint.client { error("credential provider said fixture-private-key") }
            val providerFailure = expectFailure<AnthropicModelException> { missing.generate("Find notes") {} }
            assertEquals(AnthropicModelException.Reason.Credentials, providerFailure.reason)
            assertFalse(providerFailure.stackTraceToString().contains("fixture-private-key"))
        }
    }
}

private const val NOTE_SCHEMA = """{"type":"object","properties":{"from":{"type":"string"},"until":{"type":"string"},"query":{"type":"string"}},"required":["from","until","query"]}"""
private const val PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

private class Endpoint : AutoCloseable {
    private val responses = LinkedBlockingQueue<(HttpExchange) -> Unit>()
    private val requests = LinkedBlockingQueue<ReceivedRequest>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.use {
                requests.add(
                    ReceivedRequest(
                        exchange.requestURI.path,
                        exchange.requestMethod,
                        exchange.requestHeaders.getFirst("x-api-key"),
                        exchange.requestHeaders.getFirst("Authorization"),
                        exchange.requestHeaders.getFirst("anthropic-version"),
                        json(exchange.requestBody.bufferedReader(Charsets.UTF_8).readText()),
                        System.nanoTime(),
                        System.currentTimeMillis(),
                    ),
                )
                (responses.poll() ?: error("Unexpected request"))(exchange)
            }
        }
        start()
    }

    fun client(
        promptCaching: Boolean = true,
        supportsImages: Boolean = true,
        supportsTools: Boolean = true,
        credential: suspend () -> AnthropicCredential = { AnthropicCredential.ApiKey("fixture-key") },
    ) = AnthropicModelClient(
        AnthropicSettings(
            "fixture-model", 16_000, baseUrl = "http://127.0.0.1:${server.address.port}/proxy/",
            promptCaching = promptCaching, supportsImages = supportsImages, supportsTools = supportsTools,
        ),
        credential,
    )

    fun enqueue(response: (HttpExchange) -> Unit) {
        responses.add(response)
    }

    val pendingRequestCount: Int get() = requests.size

    fun request(): ReceivedRequest = checkNotNull(requests.poll(2, TimeUnit.SECONDS))

    override fun close() = server.stop(0)
}

private data class ReceivedRequest(
    val path: String,
    val method: String,
    val apiKey: String?,
    val authorization: String?,
    val version: String?,
    val body: JsonObject,
    val receivedAt: Long,
    val receivedAtWallClock: Long,
)

private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

private inline fun <reified T : Exception> expectFailure(block: () -> Unit): T {
    try {
        block()
    } catch (failure: Exception) {
        if (failure is T) return failure
        throw AssertionError("Expected ${T::class.simpleName}", failure)
    }
    throw AssertionError("Expected ${T::class.simpleName}")
}

private fun HttpExchange.overloadAfterMessageStart(retryAfter: String) {
    responseHeaders.set("Retry-After", retryAfter)
    stream(
        messageStart("""{"input_tokens":1,"output_tokens":0}""") +
            event("error", ""","error":{"type":"overloaded_error"}"""),
    )
}

private fun HttpExchange.stream(body: String) {
    responseHeaders.set("Content-Type", "text/event-stream")
    responseBody.use {
        sendResponseHeaders(200, 0)
        it.write(body.toByteArray(Charsets.UTF_8))
    }
}

private fun HttpExchange.status(code: Int, retryAfter: String? = null, body: String = "{}") {
    retryAfter?.let { responseHeaders.set("Retry-After", it) }
    val bytes = body.toByteArray(Charsets.UTF_8)
    sendResponseHeaders(code, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

private fun event(type: String, fields: String = "") = "event: $type\ndata: {\"type\":\"$type\"$fields}\n\n"

private fun messageStart(usage: String) = event("message_start", ""","message":{"content":[],"usage":$usage}""")

private fun thinkingBlocks() =
    event("content_block_start", ""","index":0,"content_block":{"type":"thinking","thinking":""}""") +
        event("content_block_delta", ""","index":0,"delta":{"type":"thinking_delta","thinking":"private-canary"}""") +
        event("content_block_delta", ""","index":0,"delta":{"type":"signature_delta","signature":"private-canary"}""") +
        event("content_block_stop", ""","index":0""") +
        event("content_block_start", ""","index":1,"content_block":{"type":"redacted_thinking","data":"private-canary"}""") +
        event("content_block_stop", ""","index":1""")

private fun textResponse(vararg text: String, stopReason: String = "end_turn") = buildString {
    append(messageStart("""{"input_tokens":10,"cache_creation_input_tokens":5,"cache_read_input_tokens":3,"output_tokens":1}"""))
    append(event("content_block_start", ""","index":0,"content_block":{"type":"text","text":""}"""))
    for (part in text) {
        append(event("content_block_delta", ""","index":0,"delta":{"type":"text_delta","text":"$part"}"""))
    }
    append(event("content_block_stop", ""","index":0"""))
    append(event("message_delta", ""","delta":{"stop_reason":"$stopReason"},"usage":{"output_tokens":7}"""))
    append(event("message_stop"))
}

private fun toolResponse(stopReason: String = "tool_use") = buildString {
    append(messageStart("""{"input_tokens":12,"output_tokens":1}"""))
    append(event("content_block_start", ""","index":0,"content_block":{"type":"text","text":""}"""))
    append(event("content_block_delta", ""","index":0,"delta":{"type":"text_delta","text":"Looking. "}"""))
    append(event("content_block_stop", ""","index":0"""))
    append(event("content_block_start", ""","index":1,"content_block":{"type":"tool_use","id":"call-notes","name":"search_notes","input":{}}"""))
    append(event("content_block_delta", ""","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"from\":\"2026-12-07\","}"""))
    append(event("content_block_delta", ""","index":1,"delta":{"type":"input_json_delta","partial_json":"\"until\":\"2026-12-14\",\"query\":\"meeting\"}"}"""))
    append(event("content_block_stop", ""","index":1"""))
    append(event("message_delta", ""","delta":{"stop_reason":"$stopReason"},"usage":{"output_tokens":9}"""))
    append(event("message_stop"))
}
