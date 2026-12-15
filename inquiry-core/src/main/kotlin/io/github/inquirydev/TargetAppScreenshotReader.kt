@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev

import android.content.ComponentName
import android.content.Context
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject

/** Binary protocol between Inquiry artifacts. Applications should use the screenshot installation API. */
@RequiresOptIn
@Retention(AnnotationRetention.BINARY)
annotation class InternalScreenCaptureApi

@InternalScreenCaptureApi
@get:JvmSynthetic
val screenshotFixture = ComponentName("dev.inquiry.logistics", "dev.inquiry.logistics.LogisticsActivity")

/** Internal protocol to the fixed SDK implementation. */
@InternalScreenCaptureApi
interface TargetAppScreenshotReader : AutoCloseable {
    @JvmSynthetic fun available(): Boolean

    /** Arm one consented read, then return the work to perform under the current Target App Grant. */
    @JvmSynthetic suspend fun awaitRead(): (suspend () -> CheckedTargetAppScreen)?
}

@InternalScreenCaptureApi
class CheckedTargetAppScreen(val observation: JsonObject, val image: ModelImage? = null)

internal class ScreenshotReaderInstallation(private val app: Context) {
    private val state = MutableStateFlow<ScreenshotCapability>(ScreenshotCapability.Ready)
    val checks = state.asStateFlow()

    // Core cannot depend on UI Operation. Resolve only the SDK class, with the SDK class loader.
    private val constructor = runCatching {
        Class.forName("io.github.inquirydev.ui.ScopedScreenshotReader", false, javaClass.classLoader)
            .asSubclass(TargetAppScreenshotReader::class.java)
            .getDeclaredConstructor(Context::class.java, MutableStateFlow::class.java)
            .apply { isAccessible = true }
    }.getOrNull()
    private val platform = newReader()

    fun available(): Boolean = platform?.available() == true

    @JvmSynthetic
    fun newReader(): TargetAppScreenshotReader? =
        runCatching { constructor?.newInstance(app, state) }.getOrNull()
}

internal class ModelScreens : AbstractCoroutineContextElement(Key), AutoCloseable {
    companion object Key : CoroutineContext.Key<ModelScreens>

    private val readers = mutableMapOf<String, TargetAppScreenshotReader>()
    @get:JvmSynthetic
    @set:JvmSynthetic
    var image: ModelImage? = null

    @JvmSynthetic
    fun reader(name: String, factory: () -> TargetAppScreenshotReader?): TargetAppScreenshotReader? =
        readers[name] ?: factory()?.also { readers[name] = it }

    override fun close() {
        image = null
        readers.values.forEach { runCatching { it.close() } }
        readers.clear()
    }
}

/** A pending attachment is visible only to its own handler until that handler succeeds. */
internal class ScreenAttachment : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ScreenAttachment>
    @get:JvmSynthetic
    @set:JvmSynthetic
    var image: ModelImage? = null
}
