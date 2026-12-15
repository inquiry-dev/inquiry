package io.github.inquirydev

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
data class FileRef(val id: String, val name: String, val mimeType: String, val sizeBytes: Long?)

sealed interface FileReadResult {
    /** The caller owns the stream and must close it. */
    class Opened(val stream: InputStream) : FileReadResult
    data object Unavailable : FileReadResult
    data object NeedsReselection : FileReadResult
}

sealed interface ConversationCloseResult {
    data object Closed : ConversationCloseResult
    data object Unfinished : ConversationCloseResult
    data object Unavailable : ConversationCloseResult
}

/** A file or Conversation operation failed. The message contains no locator. */
class FileOperationException internal constructor(message: String) : IOException(message)

class Conversations internal constructor(private val queue: TaskQueue, private val resolver: ContentResolver?) {
    fun files(conversationId: String): ConversationFiles = ConversationFiles(queue.records, conversationId, resolver)

    internal fun toolFiles(task: TaskHandle, owner: Job): ConversationFiles =
        ConversationFiles(queue.records, task.conversationId, resolver, owner, task::fileCreated)

    /** Close an idle Conversation and release its files, keeping its Task records. */
    suspend fun close(conversationId: String): ConversationCloseResult = try {
        queue.closeConversation(conversationId)
    } catch (_: IOException) {
        throw FileOperationException("Could not close conversation")
    }

    /** Delete the Task records of a closed Conversation. Returns false for an open or missing one. */
    suspend fun deleteHistory(conversationId: String): Boolean = try {
        queue.deleteHistory(conversationId)
    } catch (_: IOException) {
        throw FileOperationException("Could not delete conversation history")
    }
}

/** File IDs address one Conversation in this Inquiry's record store. */
class ConversationFiles private constructor(
    private val records: TaskRecords,
    private val conversationId: String,
    private val resolver: ContentResolver?,
    private val owner: Job?,
    private val onCreated: ((String) -> Unit)?,
    private val onReleased: ((String) -> Unit)?,
) {
    internal constructor(
        records: TaskRecords,
        conversationId: String,
        resolver: ContentResolver?,
        owner: Job? = null,
        onCreated: ((String) -> Unit)? = null,
    ) : this(records, conversationId, resolver, owner, onCreated, null)

    private val store get() = records.files

    internal suspend fun <T> withImports(handle: suspend (ConversationFiles) -> T): T {
        val created = ConcurrentHashMap.newKeySet<String>()
        val imports = ConversationFiles(
            records, conversationId, resolver, owner,
            onCreated = { created.add(it) }, onReleased = { created.remove(it) },
        )
        try {
            val result = handle(imports)
            ensureActive()
            created.forEach { onCreated?.invoke(it) }
            return result
        } catch (error: Exception) {
            val cleanup = ConversationFiles(records, conversationId, resolver)
            withContext(NonCancellable) {
                created.forEach { id ->
                    try {
                        cleanup.release(id)
                    } catch (_: IOException) {
                        // Closing the Conversation can retry deletion.
                    }
                }
            }
            throw error
        }
    }

    /** Stream a new file into SDK storage. The output stream is owned and closed by the SDK. */
    suspend fun create(
        name: String,
        mimeType: String,
        write: suspend (OutputStream) -> Unit,
    ): FileRef = publish(name, mimeType, null) { staging ->
        val path = staging.resolve("content")
        val context = currentCoroutineContext()
        Files.newOutputStream(path).use { output ->
            write(FileOutput(output) {
                context.ensureActive()
                ensureToolActive()
            })
        }
        Files.size(path)
    }.also { onCreated?.invoke(it.id) }

    /** Register a Host App file in place. The Host App retains ownership of the original. */
    suspend fun register(file: File, mimeType: String, name: String = file.name): FileRef {
        val source = ExternalFile.Local(file.absolutePath)
        return publish(name, mimeType, source) {
            source.open(null).use { Files.size(File(source.path).toPath()) }
        }
    }

    /**
     * Register a readable Android content URI. Use [persistReadPermission] only when Android
     * offered a persistable read grant. The grant belongs to the Host App.
     */
    suspend fun register(
        uri: Uri,
        name: String,
        mimeType: String,
        sizeBytes: Long? = null,
        persistReadPermission: Boolean = false,
    ): FileRef {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank()) {
            "Expected an Android content document"
        }
        require(sizeBytes == null || sizeBytes >= 0) { "File size must be nonnegative" }
        val android = resolver ?: throw FileOperationException("Android documents are unavailable")
        val source = ExternalFile.Document(uri.toString())
        return publish(name, mimeType, source) {
            source.open(android).use { }
            currentCoroutineContext().ensureActive()
            if (persistReadPermission) android.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            sizeBytes
        }
    }

    internal suspend fun registerSelection(
        uri: Uri, name: String, mimeType: String, sizeBytes: Long?, mode: Int,
    ): FileRef {
        val android = resolver ?: throw FileOperationException("Android documents are unavailable")
        val source = ExternalFile.Document(uri.toString(), mode)
        return publish(name, mimeType, source) {
            // Verify access while the Activity result's temporary permission is still alive.
            if (mode and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0) source.verifyWritable(android)
            source.open(android).use { }
            ensureActive()
            android.takePersistableUriPermission(uri, mode)
            if (!source.hasGrant(android, mode)) throw FileOperationException("Could not retain document access")
            sizeBytes
        }.also { onCreated?.invoke(it.id) }
    }

    /**
     * Write to a destination returned by create_document in this Conversation.
     * The provider may keep a partial write if writing fails or is cancelled.
     */
    suspend fun writeDocument(id: String, write: suspend (OutputStream) -> Unit) = withContext(Dispatchers.IO) {
        if (!isFileId(id) || !isFileId(conversationId)) {
            throw FileOperationException("Document destination is unavailable")
        }
        val android = resolver ?: throw FileOperationException("Android documents are unavailable")
        val entry = store.entry(conversationId, id)
        val source = records.withConversationLock {
            ensureActive()
            if (isOpen() && !store.needsReselection(entry)) store.read(entry, id)?.external else null
        } as? ExternalFile.Document ?: throw FileOperationException("Document destination is unavailable")
        val mode = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (source.selectionMode and mode == 0 || !source.hasGrant(android, source.selectionMode)) {
            throw FileOperationException("Document destination is unavailable")
        }
        try {
            val context = currentCoroutineContext()
            ensureActive()
            val output = android.openOutputStream(Uri.parse(source.uri), "wt")
                ?: throw FileNotFoundException()
            output.use {
                write(FileOutput(it) {
                    context.ensureActive()
                    ensureToolActive()
                })
            }
            ensureActive()
        } catch (error: Exception) {
            ensureActive()
            if (error is CancellationException) throw error
            throw FileOperationException("Could not write document")
        }
    }

    private suspend fun publish(
        name: String,
        mimeType: String,
        external: ExternalFile?,
        prepare: suspend (Path) -> Long?,
    ): FileRef {
        val displayName = name.takeIf {
            it.isNotBlank() && it.none { c -> c == '/' || c == '\\' || c == ':' || c.isISOControl() }
        } ?: "file"
        require(mimeType.matches(mimeTypePattern)) { "Invalid MIME type" }
        var pending: Path? = null
        var published: Path? = null
        try {
            val ref = withContext(Dispatchers.IO) {
                ensureActive()
                val staging = records.withConversationLock {
                    if (!isOpen()) throw FileOperationException("Conversation is unavailable")
                    store.stage(conversationId).also { pending = it }
                }
                try {
                    val size = prepare(staging)
                    records.withConversationLock {
                        ensureActive()
                        if (!isOpen()) throw FileOperationException("Conversation is unavailable")
                        val ref = FileRef(UUID.randomUUID().toString(), displayName, mimeType, size)
                        val target = store.publish(conversationId, staging, StoredFile(ref, external))
                        published = target
                        pending = null
                        ref
                    }
                } finally {
                    pending?.let { store.removeEntry(it) }
                    pending = null
                }
            }
            ensureActive()
            return ref
        } catch (error: Exception) {
            (published ?: pending)?.let { entry ->
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        records.withConversationLock { store.removeEntry(entry) }
                    } catch (_: IOException) {
                        // A later close retries cleanup. Preserve the caller's cancellation.
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (error is CancellationException || error is FileOperationException) throw error
            throw FileOperationException("Could not save file")
        }
    }

    internal suspend fun reference(id: String): FileRef? = withContext(Dispatchers.IO) {
        if (!isFileId(id) || !isFileId(conversationId)) return@withContext null
        records.withConversationLock {
            ensureActive()
            if (!isOpen()) null else store.read(store.entry(conversationId, id), id)?.ref
        }
    }

    /** Reopen the file for a fresh sequential read. */
    suspend fun openRead(id: String): FileReadResult {
        if (!isFileId(id) || !isFileId(conversationId)) return FileReadResult.Unavailable
        var stream: InputStream? = null
        try {
            val result = withContext(Dispatchers.IO) {
                ensureActive()
                val entry = store.entry(conversationId, id)
                val saved = records.withConversationLock {
                    if (isOpen()) store.read(entry, id) else null
                } ?: return@withContext FileReadResult.Unavailable
                if (saved.external is ExternalFile.Document && resolver == null) {
                    return@withContext FileReadResult.Unavailable
                }
                if (saved.external != null && store.needsReselection(entry)) {
                    return@withContext FileReadResult.NeedsReselection
                }
                val input = try {
                    if (saved.external is ExternalFile.Document &&
                        !saved.external.hasGrant(checkNotNull(resolver), saved.external.selectionMode)
                    ) throw FileNotFoundException()
                    saved.external?.open(resolver) ?: Files.newInputStream(entry.resolve("content"), NOFOLLOW_LINKS)
                } catch (error: Exception) {
                    ensureActive()
                    if (error is CancellationException) throw error
                    if (saved.external == null) return@withContext FileReadResult.Unavailable
                    return@withContext records.withConversationLock {
                        if (!isOpen() || store.read(entry, id) == null) {
                            FileReadResult.Unavailable
                        } else {
                            store.invalidate(entry)
                            FileReadResult.NeedsReselection
                        }
                    }
                }
                stream = input
                records.withConversationLock {
                    ensureActive()
                    when {
                        !isOpen() || store.read(entry, id) == null -> FileReadResult.Unavailable
                        saved.external != null && store.needsReselection(entry) -> FileReadResult.NeedsReselection
                        else -> FileReadResult.Opened(FileInput(input))
                    }
                }
            }
            ensureActive()
            if (result !is FileReadResult.Opened) stream?.let { runCatching { it.close() } }
            return result
        } catch (error: Exception) {
            stream?.let { runCatching { it.close() } }
            currentCoroutineContext().ensureActive()
            if (error is CancellationException) throw error
            return FileReadResult.Unavailable
        }
    }

    /** Invalidate this ID and delete its SDK-managed bytes. */
    suspend fun release(id: String): Boolean {
        if (!isFileId(id)) return false
        return try {
            records.withConversationLock {
                ensureActive()
                if (!isOpen()) return@withConversationLock false
                val entry = store.entry(conversationId, id)
                if (store.read(entry, id) == null) return@withConversationLock false
                store.removeEntry(entry)
                onReleased?.invoke(id)
                true
            }
        } catch (_: IOException) {
            throw FileOperationException("Could not release file")
        }
    }

    private suspend fun isOpen(): Boolean =
        records.hasConversation(conversationId) && !store.isClosed(conversationId)

    private suspend fun ensureActive() {
        currentCoroutineContext().ensureActive()
        ensureToolActive()
    }

    private fun ensureToolActive() {
        if (owner?.isActive == false) throw FileOperationException("Host Tool has finished")
    }
}

private val idPattern = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
internal fun isFileId(id: String): Boolean = id.matches(idPattern)
internal val mimeTypePattern = Regex("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+")

private class FileOutput(private val output: OutputStream, private val checkActive: () -> Unit) : OutputStream() {
    override fun write(byte: Int) {
        checkActive()
        output.write(byte)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        checkActive()
        output.write(bytes, offset, length)
    }

    override fun flush() {
        checkActive()
        output.flush()
    }

    override fun close() = output.close()
}

// Stream failures from a filesystem or provider may embed its private locator.
private class FileInput(private val input: InputStream) : InputStream() {
    override fun read(): Int = io { input.read() }
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int = io { input.read(bytes, offset, length) }
    override fun skip(count: Long): Long = io { input.skip(count) }
    override fun available(): Int = io { input.available() }
    override fun close() = io { input.close() }

    private inline fun <T> io(action: () -> T): T = try {
        action()
    } catch (_: IOException) {
        throw FileOperationException("Could not read file")
    } catch (_: SecurityException) {
        throw FileOperationException("File access was lost")
    }
}

@Serializable
internal data class StoredFile(val ref: FileRef, val external: ExternalFile?)

@Serializable
internal sealed interface ExternalFile {
    suspend fun open(resolver: ContentResolver?): InputStream

    @Serializable
    @SerialName("local")
    data class Local(val path: String) : ExternalFile {
        override suspend fun open(resolver: ContentResolver?): InputStream {
            val source = File(path).toPath()
            if (!Files.isRegularFile(source, NOFOLLOW_LINKS)) throw FileNotFoundException()
            return Files.newInputStream(source, NOFOLLOW_LINKS)
        }
    }

    @Serializable
    @SerialName("document")
    data class Document(val uri: String, val selectionMode: Int = 0) : ExternalFile {
        fun hasGrant(resolver: ContentResolver, mode: Int): Boolean =
            mode == 0 || resolver.persistedUriPermissions.any {
                it.uri == Uri.parse(uri) &&
                    (mode and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0 || it.isReadPermission) &&
                    (mode and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0 || it.isWritePermission)
            }

        fun verifyWritable(resolver: ContentResolver) {
            val fd = resolver.openFileDescriptor(Uri.parse(uri), "rw") ?: throw FileNotFoundException()
            fd.close()
        }

        override suspend fun open(resolver: ContentResolver?): InputStream = suspendCancellableCoroutine { call ->
            val signal = CancellationSignal()
            call.invokeOnCancellation { signal.cancel() }
            try {
                val descriptor = checkNotNull(resolver).openAssetFileDescriptor(Uri.parse(uri), "r", signal)
                    ?: throw FileNotFoundException()
                val stream = try {
                    descriptor.createInputStream()
                } catch (error: Exception) {
                    runCatching { descriptor.close() }
                    throw error
                }
                call.resume(stream) { _, input, _ -> runCatching { input.close() } }
            } catch (error: Exception) {
                call.resumeWith(Result.failure(error))
            }
        }
    }
}

internal class ConversationFileStore(directory: File?) {
    private val root by lazy {
        directory?.resolve("conversation-files")?.toPath()
            ?: File(System.getProperty("java.io.tmpdir"), "inquiry-files-${UUID.randomUUID()}").toPath()
    }

    fun stage(conversationId: String): Path =
        Files.createTempDirectory(Files.createDirectories(root.resolve(conversationId)), ".pending-")

    fun entry(conversationId: String, id: String): Path = root.resolve(conversationId).resolve(id)

    fun isClosed(conversationId: String): Boolean =
        !Files.notExists(root.resolve(conversationId).resolve("closed"))

    fun close(conversationId: String) {
        val folder = Files.createDirectories(root.resolve(conversationId))
        if (!isClosed(conversationId)) Files.createFile(folder.resolve("closed"))
        Files.newDirectoryStream(folder).use { entries ->
            for (entry in entries) {
                val name = entry.fileName.toString()
                if (isFileId(name) || name.startsWith(".pending-")) removeEntry(entry)
            }
        }
    }

    fun forget(conversationId: String) {
        val folder = root.resolve(conversationId)
        Files.deleteIfExists(folder.resolve("closed"))
        Files.deleteIfExists(folder)
    }

    fun publish(conversationId: String, staging: Path, saved: StoredFile): Path {
        staging.resolve("ref.json").toFile().writeText(Json.encodeToString(saved))
        val target = entry(conversationId, saved.ref.id)
        Files.createDirectories(target.parent)
        return Files.move(staging, target, ATOMIC_MOVE)
    }

    fun read(entry: Path, id: String): StoredFile? = try {
        Json.decodeFromString<StoredFile>(entry.resolve("ref.json").toFile().readText()).takeIf { it.ref.id == id }
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    }

    fun needsReselection(entry: Path): Boolean = !Files.notExists(entry.resolve("unavailable"))

    fun invalidate(entry: Path) {
        if (!needsReselection(entry)) Files.createFile(entry.resolve("unavailable"))
    }

    fun removeEntry(entry: Path) {
        Files.deleteIfExists(entry.resolve("content"))
        Files.deleteIfExists(entry.resolve("ref.json"))
        Files.deleteIfExists(entry.resolve("unavailable"))
        Files.deleteIfExists(entry)
    }
}
