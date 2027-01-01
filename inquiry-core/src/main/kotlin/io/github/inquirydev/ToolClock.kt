package io.github.inquirydev

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class ToolExpired : CancellationException()

/** A child of the Task deadline. Only time spent waiting for Host UI is excluded. */
internal class ToolClock(
    private val handler: CoroutineScope,
    private var remaining: Duration,
    private val time: TimeSource,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolClock>

    private var started: TimeMark? = null
    private var alarm: Job? = null

    @Synchronized
    fun resume() {
        val interval: TimeMark = time.markNow()
        started = interval
        val deadline = interval + remaining
        alarm = handler.launch {
            while (!deadline.hasPassedNow()) delay(-deadline.elapsedNow())
            if (synchronized(this@ToolClock) { started === interval }) handler.cancel(ToolExpired())
        }
    }

    fun pause() {
        val expired = synchronized(this) {
            val interval = started ?: return
            started = null
            alarm?.cancel()
            remaining -= interval.elapsedNow()
            remaining <= Duration.ZERO
        }
        if (expired) handler.cancel(ToolExpired())
    }
}

internal suspend fun runHandler(
    timeoutMillis: Long,
    time: TimeSource,
    block: suspend () -> ToolResult,
): ToolResult =
    try {
        coroutineScope {
            val clock = ToolClock(this, timeoutMillis.milliseconds, time)
            clock.resume()
            try {
                withContext(clock) { block() }
            } finally {
                clock.pause()
            }
        }
    } catch (_: ToolExpired) {
        currentCoroutineContext().ensureActive()
        recordToolTimeout()
        ToolResult(error = "Tool timed out")
    }
