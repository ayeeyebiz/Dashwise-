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

data class OcrTextLine(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val hasValidBounds: Boolean
        get() = right > left && bottom > top
}

data class DetailedOcrOutput(
    val text: String,
    val lines: List<OcrTextLine> = emptyList()
)

sealed class OcrResult {
    data class Success(
        val text: String,
        val latencyMs: Long,
        val lineCount: Int,
        val lines: List<OcrTextLine> = emptyList()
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

    suspend fun recognizeDetailed(bitmap: Bitmap): DetailedOcrOutput {
        return DetailedOcrOutput(text = recognize(bitmap), lines = emptyList())
    }
}

class MlKitTextRecognitionBackend : TextRecognitionBackend {
    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    override suspend fun recognize(bitmap: Bitmap): String {
        return recognizeDetailed(bitmap).text
    }

    override suspend fun recognizeDetailed(bitmap: Bitmap): DetailedOcrOutput {
        val image = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    if (cont.isActive) {
                        val extractedLines = mutableListOf<OcrTextLine>()
                        for (block in visionText.textBlocks) {
                            for (line in block.lines) {
                                val box = line.boundingBox
                                val txt = line.text.trim()
                                if (txt.isNotEmpty() && box != null) {
                                    extractedLines.add(
                                        OcrTextLine(
                                            text = txt,
                                            left = box.left,
                                            top = box.top,
                                            right = box.right,
                                            bottom = box.bottom
                                        )
                                    )
                                }
                                // Also capture standalone short action elements (e.g., "Accept", "Match", "X")
                                for (element in line.elements) {
                                    val eText = element.text.trim()
                                    val eBox = element.boundingBox
                                    if (eBox != null &&
                                        eText.isNotEmpty() &&
                                        !eText.equals(txt, ignoreCase = true) &&
                                        (eText.equals("Accept", ignoreCase = true) ||
                                            eText.equals("Match", ignoreCase = true) ||
                                            eText.equals("Decline", ignoreCase = true) ||
                                            eText.equals("X", ignoreCase = true) ||
                                            eText == "✕" ||
                                            eText == "×")
                                    ) {
                                        extractedLines.add(
                                            OcrTextLine(
                                                text = eText,
                                                left = eBox.left,
                                                top = eBox.top,
                                                right = eBox.right,
                                                bottom = eBox.bottom
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        cont.resume(
                            DetailedOcrOutput(
                                text = visionText.text,
                                lines = extractedLines
                            )
                        )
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
 * Exposes line/action pixel bounding boxes so platforms that hide Accessibility nodes
 * (such as Uber Driver) can still be read and tapped accurately.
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
                val detailed = withTimeout(timeoutMs) {
                    backend.recognizeDetailed(bitmap)
                }
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val lineCount = detailed.text.lines().count { it.isNotBlank() }
                OcrResult.Success(
                    text = detailed.text,
                    latencyMs = elapsed,
                    lineCount = lineCount,
                    lines = detailed.lines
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
