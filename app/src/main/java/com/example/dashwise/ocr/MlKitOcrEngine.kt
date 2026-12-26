package com.example.dashwise.ocr

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed class OcrResult {
    data class Success(
        val text: String,
        val latencyMs: Long,
        val lineCount: Int
    ) : OcrResult()

    data class TimedOut(
        val timeoutMs: Long,
        val recovered: Boolean = true
    ) : OcrResult()

    data class Failure(
        val reason: String,
        val latencyMs: Long
    ) : OcrResult()
}

interface TextRecognitionBackend {
    suspend fun recognize(bitmap: Bitmap): String
}

class MlKitTextRecognitionBackend : TextRecognitionBackend {
    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    override suspend fun recognize(bitmap: Bitmap): String {
        val image = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    if (cont.isActive) {
                        cont.resume(visionText.text)
                    }
                }
                .addOnFailureListener { exc ->
                    if (cont.isActive) {
                        cont.resumeWithException(exc)
                    }
                }
        }
    }
}

/**
 * Bounded-concurrency, timeout-safe wrapper around Google ML Kit on-device OCR.
 * Guarantees no indefinite capture locks and limits concurrent OCR passes to 1.
 */
class MlKitOcrEngine(
    private val backend: TextRecognitionBackend = MlKitTextRecognitionBackend(),
    private val defaultTimeoutMs: Long = 1_500L
) {
    private val concurrencyGate = Semaphore(permits = 1)

    suspend fun recognizeBitmap(
        bitmap: Bitmap,
        timeoutMs: Long = defaultTimeoutMs
    ): OcrResult {
        val startMs = System.currentTimeMillis()
        return concurrencyGate.withPermit {
            try {
                val extracted = withTimeout(timeoutMs) {
                    backend.recognize(bitmap)
                }
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val lines = extracted.lines().count { it.isNotBlank() }
                OcrResult.Success(
                    text = extracted,
                    latencyMs = elapsed,
                    lineCount = lines
                )
            } catch (_: TimeoutCancellationException) {
                OcrResult.TimedOut(timeoutMs = timeoutMs, recovered = true)
            } catch (e: Exception) {
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                OcrResult.Failure(
                    reason = e.message ?: "OCR recognition failed",
                    latencyMs = elapsed
                )
            }
        }
    }
}
