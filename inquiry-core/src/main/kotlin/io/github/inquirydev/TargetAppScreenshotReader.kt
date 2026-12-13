package io.github.inquirydev

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.JsonObject

/** Task-owned adapter for the optional UI screenshot module. */
interface TargetAppScreenshotReader : AutoCloseable {
    /** Arm one consented read, then return the work to perform under the current Target App Grant. */
    suspend fun awaitRead(): (suspend () -> CheckedTargetAppScreen)?
}

/** The adapter supplies an image only after completing its on-device safety checks. */
class CheckedTargetAppScreen(val observation: JsonObject, val image: ModelImage? = null)

internal class ModelScreens : AbstractCoroutineContextElement(Key), AutoCloseable {
    companion object Key : CoroutineContext.Key<ModelScreens>

    private val readers = mutableMapOf<String, TargetAppScreenshotReader>()
    var image: ModelImage? = null

    fun reader(name: String, factory: () -> TargetAppScreenshotReader): TargetAppScreenshotReader =
        readers.getOrPut(name, factory)

    override fun close() {
        image = null
        readers.values.forEach { runCatching { it.close() } }
        readers.clear()
    }
}

/** A pending attachment is visible only to its own handler until that handler succeeds. */
internal class ScreenAttachment : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ScreenAttachment>
    var image: ModelImage? = null
}
