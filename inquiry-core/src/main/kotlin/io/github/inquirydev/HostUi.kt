package io.github.inquirydev

import android.app.Activity
import android.os.Looper
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class HostUiRequest(val id: String, val toolCallId: String)

/** Attach an eligible Activity in onResume and detach it before leaving onPause. */
class HostUi internal constructor() {
    private val screen = MutableStateFlow<Activity?>(null)

    fun attach(activity: Activity) {
        check(Looper.myLooper() == Looper.getMainLooper())
        screen.value = activity
    }

    fun detach(activity: Activity) {
        check(Looper.myLooper() == Looper.getMainLooper())
        screen.compareAndSet(activity, null)
    }

    internal fun current() = screen.value?.takeUnless { it.isFinishing || it.isDestroyed }

    internal suspend fun awaitScreen() {
        screen.first { current() != null }
    }
}

internal class HostUiCall(val ui: HostUi, val task: TaskHandle, val callId: String) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<HostUiCall>
    val lock = Mutex()
}

/**
 * From a registered Host Tool, wait for a resumed screen and use it on the main thread.
 * The callback must return promptly and must not retain the Activity.
 */
suspend fun <T> withHostUi(block: (Activity) -> T): T {
    val call = checkNotNull(currentCoroutineContext()[HostUiCall]) { "Requires a running Host Tool" }
    return call.lock.withLock {
        withContext(Dispatchers.Main.immediate) {
            val step = call.task.state.value.step
            val clock = checkNotNull(currentCoroutineContext()[ToolClock])
            while (call.ui.current() == null) {
                clock.pause()
                val request = HostUiRequest(UUID.randomUUID().toString(), call.callId)
                try {
                    call.task.publish(TaskEvent.HostUiRequested(request, step))
                    call.ui.awaitScreen()
                    call.task.publish(TaskEvent.HostUiReturned(request, step))
                } finally {
                    clock.resume()
                }
                // The Activity may have paused during the disk write. Check again on Main.
            }
            currentCoroutineContext().ensureActive()
            block(checkNotNull(call.ui.current()))
        }
    }
}
