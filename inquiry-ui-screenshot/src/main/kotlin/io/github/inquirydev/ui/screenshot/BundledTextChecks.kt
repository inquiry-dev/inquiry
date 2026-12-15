@file:OptIn(io.github.inquirydev.InternalScreenCaptureApi::class)

package io.github.inquirydev.ui.screenshot

import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import io.github.inquirydev.ui.sensitiveScreenReason
import java.util.concurrent.Executor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers

internal interface TextChecks : AutoCloseable {
    suspend fun inspect(frame: CaptureFrame): CheckResult
}

internal class BundledTextChecks private constructor(private val readers: List<TextRecognizer>) : TextChecks {
    override suspend fun inspect(frame: CaptureFrame): CheckResult =
        checkAll(readers.map { reader -> suspend { inspect(reader, frame) } })

    private suspend fun inspect(reader: TextRecognizer, frame: CaptureFrame): CheckResult =
        suspendCancellableCoroutine { continuation ->
            val bitmap = frame.acquire()
            Dispatchers.Default.dispatch(EmptyCoroutineContext, Runnable {
                if (!continuation.isActive) {
                    frame.release()
                    return@Runnable
                }
                val task = try {
                    reader.process(InputImage.fromBitmap(bitmap, 0))
                } catch (failure: Throwable) {
                    frame.release()
                    continuation.resumeWithException(if (failure is LinkageError) ModelsMissing() else failure)
                    return@Runnable
                }
                task.addOnCompleteListener(Executor(Runnable::run)) { result ->
                    // The native task keeps ownership of the bitmap until it actually completes.
                    val check = try {
                        if (!continuation.isActive) return@addOnCompleteListener
                        val failure = result.exception
                        when {
                            failure is MlKitException && failure.errorCode in missingModelCodes ->
                                Result.failure(ModelsMissing())
                            !result.isSuccessful -> Result.success(CheckResult.Uncertain)
                            else -> Result.success(classify(result.result))
                        }
                    } catch (_: RuntimeException) {
                        Result.success(CheckResult.Uncertain)
                    } catch (_: OutOfMemoryError) {
                        Result.success(CheckResult.Uncertain)
                    } finally {
                        frame.release()
                    }
                    continuation.resumeWith(check)
                }
            })
        }

    override fun close() {
        readers.forEach { runCatching { it.close() } }
    }

    companion object {
        private val missingModelCodes = setOf(MlKitException.NOT_FOUND, MlKitException.UNAVAILABLE)

        fun open(): TextChecks {
            val readers = mutableListOf<TextRecognizer>()
            try {
                readers += TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                readers += TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                readers += TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                return BundledTextChecks(readers)
            } catch (failure: Throwable) {
                readers.forEach { runCatching { it.close() } }
                when (failure) {
                    is MlKitException -> when (failure.errorCode) {
                        in missingModelCodes -> throw ModelsMissing()
                        MlKitException.INTERNAL, MlKitException.ABORTED -> throw TemporaryInitializationFailure()
                        else -> throw failure
                    }
                    is LinkageError -> throw ModelsMissing()
                    else -> throw failure
                }
            }
        }

        private fun classify(text: Text): CheckResult {
            // Classify joined text for roles split over lines as well as independent text blocks.
            val whole = sensitiveScreenReason(text.text)
            if (whole != null) return CheckResult.Sensitive(whole)
            for (block in text.textBlocks) {
                val reason = sensitiveScreenReason(block.text)
                if (reason != null) return CheckResult.Sensitive(reason)
            }
            return CheckResult.Clear(text.text.isNotBlank())
        }
    }
}

internal class ModelsMissing : RuntimeException()
internal class TemporaryInitializationFailure : RuntimeException()
