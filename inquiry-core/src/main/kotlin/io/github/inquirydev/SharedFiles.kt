package io.github.inquirydev

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class ShareFailure(val reason: String, val status: UrlStatus = UrlStatus.Failed) : Exception()

internal class SharedFile(
    private val context: Context,
    private val source: ConversationFiles,
    val ref: FileRef,
    private val limit: Long?,
) {
    private val token = UUID.randomUUID().toString()
    private val directory = shareDirectory(context)
    private val pending = directory.resolve(".pending-$token")
    private val published = directory.resolve(token)
    private val lifetime = ShareLifetime(context, published)
    private var handedOff = false
    private lateinit var approvedVersion: Version

    suspend fun prepare(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val version = writeSnapshot()
        approvedVersion = version
        listOf("File name" to ref.name, "MIME type" to ref.mimeType,
            "Size" to "${version.size} bytes", "SHA-256" to version.sha256)
    }

    private fun writeSnapshotFailure(error: IOException): ShareFailure {
        val noSpace = generateSequence<Throwable>(error) { it.cause }.any { cause ->
            val message = cause.message.orEmpty()
            message.contains("ENOSPC") || message.contains("EDQUOT") ||
                message.contains("No space left on device", ignoreCase = true) ||
                message.contains("Disk quota exceeded", ignoreCase = true) ||
                message.contains("not enough space", ignoreCase = true)
        }
        return ShareFailure(if (noSpace) "insufficient_space" else "copy_failed")
    }

    private suspend fun writeSnapshot(): Version = try {
        Files.createDirectories(directory.toPath())
        val free = StatFs(directory.path).availableBytes
        Files.newOutputStream(pending.toPath()).use { output -> readVersion(output, free) }
    } catch (error: IOException) {
        throw writeSnapshotFailure(error)
    }

    suspend fun recheck() = withContext(Dispatchers.IO) {
        // Compare the current source to the preview's exact bytes, even for a stable ID and name.
        // Stop reading a larger replacement as soon as the difference is known.
        try {
            if (readVersion(maxBytes = approvedVersion.size, verifying = true) != approvedVersion ||
                source.reference(ref.id) != ref
            ) throw ShareFailure("source_changed", UrlStatus.Unavailable)
        } catch (_: IOException) {
            throw ShareFailure("file_unavailable", UrlStatus.Unavailable)
        }
    }

    private data class Version(val size: Long, val sha256: String)

    private suspend fun readVersion(
        output: OutputStream? = null,
        availableBytes: Long? = null,
        maxBytes: Long? = limit,
        verifying: Boolean = false,
    ): Version {
        val read = source.openRead(ref.id)
        val input = (read as? FileReadResult.Opened)?.stream ?: throw ShareFailure(
            if (read == FileReadResult.NeedsReselection) "needs_reselection" else "file_unavailable",
            UrlStatus.Unavailable,
        )
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var size = 0L
        input.use {
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (maxBytes != null && count > maxBytes - size) {
                    if (verifying) throw ShareFailure("source_changed", UrlStatus.Unavailable)
                    throw ShareFailure("size_limit_exceeded")
                }
                if (availableBytes != null && count > availableBytes - size) {
                    throw ShareFailure("insufficient_space")
                }
                output?.write(buffer, 0, count)
                digest.update(buffer, 0, count)
                size += count
            }
        }
        return Version(size, digest.digest().joinToString("") { "%02x".format(it) })
    }

    /** Publish a unique URI only as part of the approved, explicit Activity launch. */
    fun dispatchIntent(intent: Intent): Intent {
        try {
            lifetime.mark(pending)
            Files.move(pending.toPath(), published.toPath(), ATOMIC_MOVE)
        } catch (error: IOException) {
            throw writeSnapshotFailure(error)
        }
        val uri = Uri.Builder().scheme("content").authority(context.packageName + SHARE_AUTHORITY_SUFFIX)
            .appendPath(token).appendPath(ref.mimeType).appendPath(ref.name).build()
        return Intent(intent).putExtra(Intent.EXTRA_STREAM, uri).apply {
            clipData = ClipData.newRawUri("Shared file", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun handedOff() {
        handedOff = true
        // The Activity already has the URI and may have opened the file.
        try {
            lifetime.mark(published)
        } catch (_: IOException) {
            // The earlier mark still bounds new reads.
        }
        lifetime.scheduleCleanup()
    }

    suspend fun discardIfUndelivered() = withContext(NonCancellable + Dispatchers.IO) {
        if (!handedOff) {
            pending.delete()
            lifetime.discard()
        }
    }
}

/** Serves only approved snapshots. Android checks the temporary URI grant before calling this provider. */
class SharedFileProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = checkNotNull(context)
        val directory = shareDirectory(app)
        cleanupExecutor.execute {
            for (file in directory.listFiles().orEmpty()) {
                if (isFileId(file.name)) ShareLifetime(app, file).scheduleCleanup()
                if (file.name.startsWith(".pending-") && wallRemaining(file) == 0L) file.delete()
            }
            // A crash between writing a mark and publishing its copy can orphan the mark.
            for (stamp in timeDirectory(app).listFiles().orEmpty()) {
                if (System.currentTimeMillis() - stamp.lastModified() >= maximumShareMillis &&
                    !directory.resolve(stamp.name).exists()
                ) stamp.delete()
            }
        }
        return true
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Shared files are read-only")
        return ParcelFileDescriptor.open(availableFile(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = try {
        availableFile(uri)
        uri.pathSegments[1]
    } catch (_: FileNotFoundException) {
        null
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val file = availableFile(uri)
        val columns = (projection?.toList() ?: listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            .filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
        return MatrixCursor(columns.toTypedArray(), 1).apply {
            addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) uri.pathSegments[2] else file.length() })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    private fun availableFile(uri: Uri): File {
        val app = checkNotNull(context)
        val segments = uri.pathSegments
        if (uri.authority != app.packageName + SHARE_AUTHORITY_SUFFIX || segments.size != 3 ||
            !isFileId(segments[0]) || !segments[1].matches(mimeTypePattern)
        ) throw FileNotFoundException("Shared file unavailable")
        val file = shareDirectory(app).resolve(segments[0])
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || ShareLifetime(app, file).remaining() == 0L) {
            throw FileNotFoundException("Shared file unavailable")
        }
        return file
    }
}

private const val SHARE_AUTHORITY_SUFFIX = ".inquiry.shared-files"
private val maximumShareMillis = TimeUnit.HOURS.toMillis(24)
private fun shareDirectory(context: Context) = context.noBackupFilesDir.resolve("inquiry-shares")
private fun timeDirectory(context: Context) = context.noBackupFilesDir.resolve("inquiry-share-times")
private fun wallRemaining(file: File): Long {
    val age = System.currentTimeMillis() - file.lastModified()
    return if (age in 0 until maximumShareMillis) maximumShareMillis - age else 0L
}

private val cleanupExecutor = ScheduledThreadPoolExecutor(1) { work ->
    Thread(work, "Inquiry shared file cleanup").apply { isDaemon = true }
}

// If the device hides its boot count, only this process can attest to the same boot.
private val processKey = UUID.randomUUID().toString()
private fun bootKey(context: Context): String = try {
    Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        .takeIf { it >= 0 }?.toString() ?: processKey
} catch (_: SecurityException) {
    processKey
}

/** Each URI has its own elapsed-time origin, even for repeated shares of one File ID. */
private class ShareLifetime(private val context: Context, private val file: File) {
    private val stamp = timeDirectory(context).resolve(file.name)

    fun mark(copy: File) {
        val elapsed = SystemClock.elapsedRealtime()
        Files.setLastModifiedTime(copy.toPath(), FileTime.fromMillis(System.currentTimeMillis()))
        val directory = Files.createDirectories(stamp.toPath().parent)
        val staging = Files.createTempFile(directory, ".pending-", null)
        try {
            staging.toFile().writeText("${bootKey(context)}:$elapsed")
            Files.move(staging, stamp.toPath(), ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(staging)
        }
    }

    fun remaining(): Long {
        val saved = try {
            stamp.readText()
        } catch (_: IOException) {
            // Missing or legacy records cannot establish the elapsed deadline.
            return 0L
        }
        if (saved.substringBefore(':') != bootKey(context)) return 0L
        val start = saved.substringAfter(':', "").toLongOrNull() ?: return 0L
        val age = SystemClock.elapsedRealtime() - start
        if (age !in 0 until maximumShareMillis) return 0L
        return minOf(maximumShareMillis - age, wallRemaining(file))
    }

    fun discard(): Boolean {
        if (!file.delete() && file.exists()) return false
        return stamp.delete() || !stamp.exists()
    }

    fun scheduleCleanup() {
        val remaining = remaining()
        if (remaining > 0) {
            cleanupExecutor.schedule({ scheduleCleanup() }, remaining, TimeUnit.MILLISECONDS)
        } else if (!discard()) {
            cleanupExecutor.schedule({ scheduleCleanup() }, 1, TimeUnit.MINUTES)
        }
    }
}
