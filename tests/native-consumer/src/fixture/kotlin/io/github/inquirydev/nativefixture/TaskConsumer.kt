package io.github.inquirydev.nativefixture

import io.github.inquirydev.nativebridge.NativeHostTools
import io.github.inquirydev.nativebridge.NativeTasks

internal class TaskConsumer {
    init {
        // Preload the linked bridge for desktop JVMs that do not search beside the DLL.
        System.loadLibrary("inquiry")
        System.loadLibrary("inquiry_consumer")
    }

    external fun registerTool(registry: NativeHostTools): Boolean
    external fun registerImport(registry: NativeHostTools, path: ByteArray): Boolean
    external fun importedFile(): String?
    external fun finishImport(): Boolean
    external fun toolCalls(): Int
    external fun open(adapter: NativeTasks): Long
    external fun close(session: Long)
    external fun launch(
        session: Long, command: Int, task: ByteArray?, request: ByteArray?, input: ByteArray?, stopInCallback: Boolean,
    ): Long
    external fun take(handle: Long): ByteArray?
    external fun releases(handle: Long): Int
    external fun stoppedInCallback(handle: Long): Boolean
    external fun stop(handle: Long): Boolean
    external fun dispose(handle: Long)
}
