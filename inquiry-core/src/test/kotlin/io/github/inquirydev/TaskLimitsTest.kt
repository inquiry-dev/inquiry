package io.github.inquirydev

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskLimitsTest {
    @Test
    fun limitsArePositiveAndSurviveRecordSerializationWithLegacyDefaults() {
        val legacy = """{"id":"1","request":{"instruction":"Run","modelClientId":"local"}}"""
        val saved = Json.decodeFromString<TaskRecord>(legacy)
        assertEquals(TaskLimits(50, null, null), saved.request.limits)
        val request = saved.request.copy(questionTimeoutMillis = 2_000, limits = TaskLimits(7, 120, 5_000))
        val record = saved.copy(request = request, result = TaskResult.LimitReached)
        assertEquals(record, Json.decodeFromString<TaskRecord>(Json.encodeToString(record)))
        assertThrows(IllegalArgumentException::class.java) { TaskLimits(maxSteps = 0) }
        assertThrows(IllegalArgumentException::class.java) { TaskLimits(maxTokens = -1) }
        assertThrows(IllegalArgumentException::class.java) { TaskLimits(totalTimeoutMillis = 0) }
        assertThrows(IllegalArgumentException::class.java) {
            HostTools().register("ask_user", "Custom", "{}", timeoutMillis = 500) { null }
        }
        assertThrows(IllegalArgumentException::class.java) {
            HostTools().register("wait", "Wait", "{}", timeoutMillis = 0) { null }
        }
    }

    @Test(timeout = 5000)
    fun cancellingDuringBackoffKeepsTheSavedAnswerAndPromotesTheNextTask() = runBlocking {
        val instructions = mutableListOf<String>()
        val client = ToolModelClient { input, emit ->
            instructions += input.instruction
            if (input.instruction == "first") {
                if (input.history.isEmpty()) {
                    emit(ModelOutput.Call(ToolCall("question", "ask_user", """{"prompt":"Day?"}""")))
                } else {
                    emit(ModelOutput.Text("Incomplete"))
                    throw PartialModelResponseException()
                }
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        val task = inquiry.submit(TaskRequest("first", "local"))
        val question = task.state.first { it.pendingQuestion != null }.pendingQuestion!!
        val next = inquiry.submit(TaskRequest("second", "local"))
        val discarded = async(start = CoroutineStart.UNDISPATCHED) {
            task.events.first { it is TaskEvent.Snapshot }
        }
        assertEquals(AnswerResult.Applied, task.answer(question.id, "Friday"))
        val replacement = discarded.await() as TaskEvent.Snapshot
        assertTrue(inquiry.cancel(task.id))
        assertEquals(TaskResult.Cancelled, task.awaitResult())
        assertTrue(next.awaitResult() is TaskResult.Completed)
        assertEquals(listOf("first", "first", "second"), instructions)
        val saved = requireNotNull(inquiry.record(task.id))
        assertEquals(replacement.steps, saved.steps)
        assertEquals(listOf(UserAnswer(question.id, "Friday")), saved.steps.first().userAnswers)
        assertEquals(TaskStep(2, ""), saved.steps.last())
    }

    @Test(timeout = 5000)
    fun textOnlyClientsRespectTheTokenCapWithoutOverflow() = runBlocking {
        val client = ModelClient { _, emit ->
            emit("Done")
            TokenUsage(Long.MAX_VALUE - 1, 2)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        val request = TaskRequest("Run", "local", limits = TaskLimits(maxTokens = Long.MAX_VALUE))
        assertEquals(TaskResult.LimitReached, inquiry.submit(request).awaitResult())
        assertTrue(inquiry.submit(TaskRequest("Run", "local")).awaitResult() is TaskResult.Completed)
    }

    @Test(timeout = 5000)
    fun cancellingTheHandlerCoroutineNeverDispatchesTheNextCall() = runBlocking {
        val started = CompletableDeferred<Job>()
        var stopped = false
        var later = false
        val client = ToolModelClient { _, emit ->
            emit(ModelOutput.Call(ToolCall("1", "wait", "{}")))
            emit(ModelOutput.Call(ToolCall("2", "later", "{}")))
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        inquiry.tools.register("wait", "Wait", "{}") {
            started.complete(currentCoroutineContext().job)
            try {
                awaitCancellation()
            } finally {
                stopped = true
            }
        }
        inquiry.tools.register("later", "Later", "{}") { later = true; null }
        val task = inquiry.submit(TaskRequest("Run", "local"))
        started.await().cancel()
        task.awaitResult()
        assertTrue(stopped)
        assertEquals(false, later)
        assertEquals(listOf("1"), task.state.value.steps.single().toolCallIds)
    }

    @Test(timeout = 10000)
    fun aBrokenStreamGetsAtMostThreeRetriesWithIncreasingDelaysWithinTheStepBudget() = runBlocking {
        val attempts = mutableListOf<Long>()
        val client = ModelClient { instruction, emit ->
            attempts += System.nanoTime()
            emit("Incomplete")
            if (instruction == "invalid") error("Bad request")
            throw PartialModelResponseException()
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        val failure = TaskResult.Failed(TaskResult.Failed.Reason.ModelClientFailure)
        val exhausted = inquiry.submit(TaskRequest("broken", "local"))
        assertEquals(failure, exhausted.awaitResult())
        assertEquals("", exhausted.state.value.text)
        assertEquals(4, attempts.size)
        val gaps = attempts.zipWithNext { a, b -> (b - a) / 1_000_000 }
        assertTrue("Retry gaps in ms: $gaps", gaps[0] >= 90 && gaps[1] >= 190 && gaps[2] >= 390)
        assertTrue("Retry gaps in ms: $gaps", gaps[0] < gaps[1] && gaps[1] < gaps[2])

        attempts.clear()
        assertEquals(failure, inquiry.submit(TaskRequest("invalid", "local")).awaitResult())
        assertEquals(1, attempts.size)

        attempts.clear()
        val limited = inquiry.submit(TaskRequest("broken", "local", limits = TaskLimits(maxSteps = 2)))
        assertEquals(TaskResult.LimitReached, limited.awaitResult())
        assertEquals(2, attempts.size)
    }

    @Test(timeout = 10000)
    fun retriesReplacePartialOutputAndNeverRepeatEarlierToolEffects() = runBlocking {
        val start = CompletableDeferred<Unit>()
        val histories = mutableListOf<List<String>>()
        val calls = mutableListOf<String>()
        val client = ToolModelClient { request, emit ->
            start.await()
            histories += request.history.map { it.call.name }
            when (histories.size) {
                1 -> {
                    emit(ModelOutput.Text("Ready. "))
                    emit(ModelOutput.Call(ToolCall("a", "read", "{}")))
                }
                2 -> {
                    emit(ModelOutput.Text("Saving"))
                    emit(ModelOutput.Call(ToolCall("b", "save", "{}")))
                    emit(ModelOutput.Call(ToolCall("bad", "save", "{")))
                    throw PartialModelResponseException()
                }
                3 -> throw PartialModelResponseException() // Client held back incomplete arguments.
                4 -> {
                    emit(ModelOutput.Text("Saving. "))
                    emit(ModelOutput.Call(ToolCall("b", "save", "{}")))
                }
                else -> emit(ModelOutput.Text("Done."))
            }
            TokenUsage(2, 3)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        for (name in listOf("read", "save")) {
            inquiry.tools.register(name, name, "{}") { calls += name; null }
        }
        val task = inquiry.submit(TaskRequest("Go", "local"))
        val stream = async(start = CoroutineStart.UNDISPATCHED) { task.observe().toList() }
        start.complete(Unit)
        val text = "Ready. Saving. Done."
        assertEquals(TaskResult.Completed(text, emptyList(), emptyList(), 5, TokenUsage(6, 9)), task.awaitResult())
        assertEquals(listOf("read", "save"), calls)
        val read = listOf("read")
        assertEquals(listOf(emptyList(), read, read, read, calls), histories)
        val events = stream.await()
        assertEquals(listOf(1, 4), events.filterIsInstance<TaskEvent.Tool.Call>().map { it.stepId })
        val displayed = events.fold("") { previous, event ->
            when (event) {
                is TaskEvent.Snapshot -> event.text
                is TaskEvent.TextDelta -> previous + event.text
                else -> previous
            }
        }
        assertEquals(text, displayed)
        val saved = requireNotNull(inquiry.record(task.id))
        assertEquals(listOf("Ready. ", "", "", "Saving. ", "Done."), saved.steps.map { it.text })
    }

    @Test(timeout = 5000)
    fun toolTimeoutCancelsOnlyThatCallAndReportsFailureToTheModel() = runBlocking {
        val results = mutableListOf<ToolResult>()
        val calls = mutableListOf<String>()
        val client = ToolModelClient { input, emit ->
            if (input.history.isEmpty()) {
                for (name in listOf("typed", "raw", "later")) {
                    emit(ModelOutput.Call(ToolCall(name, name, "{}")))
                }
            } else {
                results += input.history.map { it.result }
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        suspend fun slow(name: String) {
            try {
                delay(500)
                calls += "too late"
            } finally {
                calls += name
            }
        }
        inquiry.tools.register<Unit, Unit>("typed", "Typed", timeoutMillis = 50) { slow("typed") }
        inquiry.tools.register("raw", "Raw", "{}", timeoutMillis = 50) { slow("raw"); null }
        inquiry.tools.register("later", "Later", "{}") { calls += "later"; null }

        val result = inquiry.submit(TaskRequest("Run", "local")).awaitResult()
        assertEquals(listOf("Tool timed out", "Tool timed out", null), results.map { it.error })
        assertEquals(listOf("typed", "raw", "later"), calls)
        assertTrue(result is TaskResult.Completed)
    }

    @Test(timeout = 5000)
    fun taskDeadlineCancelsAnActiveHandlerAndStopsTheRestOfTheBatch() = runBlocking {
        val calls = mutableListOf<String>()
        val client = ToolModelClient { _, emit ->
            emit(ModelOutput.Call(ToolCall("1", "slow", "{}")))
            emit(ModelOutput.Call(ToolCall("2", "later", "{}")))
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        inquiry.tools.register("slow", "Slow", "{}") {
            try {
                calls += "started"
                awaitCancellation()
            } finally {
                calls += "cancelled"
            }
        }
        inquiry.tools.register("later", "Later", "{}") { calls += "later"; null }
        val limits = TaskLimits(totalTimeoutMillis = 250)
        val task = inquiry.submit(TaskRequest("Run", "local", limits = limits))

        assertEquals(TaskResult.LimitReached, withTimeoutOrNull(2000) { task.awaitResult() })
        assertEquals(listOf("started", "cancelled"), calls)
        assertEquals(listOf("1"), task.state.value.steps.single().toolCallIds)
    }

    @Test(timeout = 5000)
    fun budgetsCountModelCallsAndCombinedUsageBeforeDispatchingMoreWork() = runBlocking {
        var effects = 0
        val client = ToolModelClient { input, emit ->
            if (input.history.isEmpty()) {
                emit(ModelOutput.Call(ToolCall("a", "read", "{}")))
                emit(ModelOutput.Call(ToolCall("b", "read", "{}")))
            }
            TokenUsage(3, 2)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        inquiry.tools.register("read", "Read", "{}") { effects++; null }
        suspend fun run(limits: TaskLimits): TaskResult {
            val request = TaskRequest("Read", "local", limits = limits)
            val task = inquiry.submit(request)
            val result = task.awaitResult()
            assertEquals(request, inquiry.record(task.id)?.request)
            return result
        }

        assertEquals(TaskResult.LimitReached, run(TaskLimits(maxSteps = 1)))
        assertEquals(TaskResult.LimitReached, run(TaskLimits(maxTokens = 5)))
        assertEquals(TaskResult.LimitReached, run(TaskLimits(maxTokens = 4)))
        assertEquals(0, effects)
        assertEquals(TaskResult.LimitReached, run(TaskLimits(maxTokens = 10)))
        assertEquals(2, effects)
        assertEquals(
            TaskResult.Completed("", emptyList(), emptyList(), 2, TokenUsage(6, 4)),
            run(TaskLimits(maxSteps = 3, maxTokens = 11)),
        )
        assertEquals(4, effects)
    }

    @Test(timeout = 5000)
    fun changedArgumentsOtherToolsSuccessAndUserRefusalBreakTheFailureStreak() = runBlocking {
        val history = mutableListOf<ToolExchange>()
        val client = ToolModelClient { request, emit ->
            if (request.history.isEmpty()) {
                for (i in 1..12) {
                    val name = if (i == 3) "copy" else "save"
                    val args = if (i == 6) """{"page":1}""" else "{}"
                    emit(ModelOutput.Call(ToolCall(i.toString(), name, args)))
                }
            } else {
                history += request.history
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        var attempts = 0
        for (name in listOf("save", "copy")) {
            inquiry.tools.register(name, name, "{}") {
                when (++attempts) {
                    8 -> null
                    10 -> throw ToolRejection()
                    else -> throw ToolFailure("No space")
                }
            }
        }

        val result = inquiry.submit(TaskRequest("Save", "local")).awaitResult()
        assertEquals(12, history.size)
        assertEquals(null, history[7].result.error)
        assertEquals("User refused", history[9].result.error)
        assertTrue(history[9].result.rejected)
        assertEquals(2, (result as TaskResult.Completed).steps)
    }

    @Test(timeout = 5000)
    fun thirdConsecutiveFailureStopsEvenInTheMiddleOfABatch() = runBlocking {
        var attempts = 0
        val client = ToolModelClient { request, emit ->
            val start = request.history.size
            if (start < 4) {
                emit(ModelOutput.Call(ToolCall("a", "save", """{"a":1,"b":2}""")))
                emit(ModelOutput.Call(ToolCall("b", "save", """{ "b":2, "a":1 }""")))
            }
            TokenUsage(1, 1)
        }
        val inquiry = Inquiry(mapOf("local" to { client }))
        inquiry.tools.register("save", "Save", "{}") {
            attempts++
            throw ToolFailure("No space")
        }

        val task = inquiry.submit(TaskRequest("Save", "local"))
        assertEquals(TaskResult.LimitReached, task.awaitResult())
        assertEquals(3, attempts)
        assertEquals(listOf(listOf("a", "b"), listOf("a")), task.state.value.steps.map { it.toolCallIds })
    }
}
