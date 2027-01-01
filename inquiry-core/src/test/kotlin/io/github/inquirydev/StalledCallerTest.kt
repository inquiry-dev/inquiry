package io.github.inquirydev

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A caller's thread, such as Android Main, can be busy or blocked when the SDK finishes its disk
 * work. That must not leave a shared lock held until the caller's thread runs again.
 */
class StalledCallerTest {
    @get:Rule val directory = TemporaryFolder()

    /** Runs a call up to its first suspension, then holds every later resumption. */
    private class StalledThread : CoroutineDispatcher() {
        private val queued = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) = queued.put(block)

        fun call(block: suspend () -> Unit) {
            CoroutineScope(this).launch { block() }
            next().run()
            // The SDK is done with its disk work and wants this thread back.
            queued.put(next())
        }

        fun release() {
            while (true) (queued.poll(500, TimeUnit.MILLISECONDS) ?: return).run()
        }

        private fun next() = checkNotNull(queued.poll(5, TimeUnit.SECONDS)) { "The call did not suspend" }
    }

    private fun inquiry(client: ModelClient = ModelClient { _, _ -> TokenUsage(1, 1) }) =
        Inquiry(mapOf("local" to { client }), directory.root)

    private fun assertOthersProceed(
        inquiry: Inquiry,
        stalled: suspend (finished: String) -> Unit,
    ): Unit = runBlocking {
        val request = TaskRequest("Go", "local")
        val finished = inquiry.submit(request).also { it.awaitResult() }.id
        val caller = StalledThread()
        try {
            caller.call { stalled(finished) }
            withTimeout(3_000) {
                val next = inquiry.submit(request)
                assertNotNull(next.awaitResult() as? TaskResult.Completed)
                inquiry.unfinished()
                inquiry.cancel(next.id)
            }
        } finally {
            caller.release()
        }
    }

    @Test fun listingUnfinishedTasks() = inquiry().let { sdk -> assertOthersProceed(sdk) { sdk.unfinished() } }

    @Test fun listingTasksAwaitingResume() = inquiry().let { sdk -> assertOthersProceed(sdk) { sdk.awaitingResume() } }

    @Test fun readingARecord() = inquiry().let { sdk -> assertOthersProceed(sdk) { sdk.record(it) } }

    @Test fun readingATrace() = inquiry().let { sdk -> assertOthersProceed(sdk) { sdk.traces.get(it) } }

    @Test fun answeringAQuestion(): Unit = runBlocking {
        val asking = object : QuestionModelClient {
            override suspend fun generate(
                instruction: String,
                askUser: suspend (String) -> UserAnswer,
                emitText: suspend (String) -> Unit,
            ): TokenUsage {
                emitText(askUser("Which week?").text)
                return TokenUsage(1, 1)
            }
        }
        val task = inquiry(asking).submit(TaskRequest("Prepare notes", "local"))
        val question = withTimeout(3_000) { task.state.first { it.pendingQuestion != null }.pendingQuestion!! }
        val caller = StalledThread()
        try {
            caller.call { task.answer(question.id, "This week") }
            val result = withTimeout(3_000) { task.awaitResult() }
            assertEquals("This week", (result as TaskResult.Completed).text)
        } finally {
            caller.release()
        }
    }
}
