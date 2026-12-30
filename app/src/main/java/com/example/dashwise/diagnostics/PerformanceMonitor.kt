package com.example.dashwise.diagnostics

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Process
import com.example.BuildConfig
import com.example.dashwise.data.DashWiseRepository
import com.example.dashwise.data.db.DiagnosticSessionEntity
import com.example.dashwise.data.db.LifecycleEventEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class LatencyStage {
    SCREENSHOT,
    BITMAP,
    OCR,
    PARSING,
    COMMIT
}

enum class DiagnosticCounter {
    UNIQUE_SIGNAL,
    RECOGNIZED_OFFER,
    OVERLAY_SHOWN,
    UNVERIFIED_SIGNAL,
    RECOVERED_OCR,
    MISSING_FIELD,
    PAYOUT_HOLD,
    MILEAGE_HOLD,
    AUTOMATION_REQUEST,
    NATIVE_DISPATCH,
    VERIFIED_ACCEPT,
    VERIFIED_DECLINE,
    PRE_TAP_TIMEOUT,
    COMPLETION_FAILURE,
    SINGLE_COMPLETION_SUCCESS,
    STACKED_COMPLETION_SUCCESS,
    ADDON_CAPTURE_SUCCESS,
    TIP_RECONCILIATION,
    SERVICE_ERROR
}

/**
 * Privacy-safe Performance Monitor.
 * - Uses anonymous order IDs (ORD-XXXX).
 * - Never stores raw customer text, addresses, PINs, signatures, or delivery photos.
 * - Starting or ending a diagnostic session NEVER clears business earnings or offer history.
 */
class PerformanceMonitor(
    private val repository: DashWiseRepository,
    private val context: Context? = null
) {
    private val mutex = Mutex()
    private val stageSampleCounts = mutableMapOf<LatencyStage, Int>()
    private val stageSampleSums = mutableMapOf<LatencyStage, Long>()

    suspend fun startNewSession(): DiagnosticSessionEntity = mutex.withLock {
        val existing = repository.getActiveDiagnosticSession()
        if (existing != null) {
            repository.upsertDiagnosticSession(existing.copy(endedAt = System.currentTimeMillis()))
        }
        stageSampleCounts.clear()
        stageSampleSums.clear()

        val session = DiagnosticSessionEntity(
            id = "diag_${UUID.randomUUID().toString().take(8)}",
            startedAt = System.currentTimeMillis(),
            endedAt = null,
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            memoryUsageMb = sampleMemoryMb(),
            cpuUsagePercent = sampleCpuPercent(),
            batteryPercent = sampleBatteryPercent()
        )
        repository.upsertDiagnosticSession(session)
        session
    }

    suspend fun endActiveSession(): DiagnosticSessionEntity? = mutex.withLock {
        val active = repository.getActiveDiagnosticSession() ?: return null
        val closed = active.copy(
            endedAt = System.currentTimeMillis(),
            memoryUsageMb = sampleMemoryMb(),
            cpuUsagePercent = sampleCpuPercent(),
            batteryPercent = sampleBatteryPercent()
        )
        repository.upsertDiagnosticSession(closed)
        closed
    }

    suspend fun increment(counter: DiagnosticCounter, delta: Int = 1) {
        mutex.withLock {
            val active = repository.getActiveDiagnosticSession() ?: return@withLock
        val updated = when (counter) {
            DiagnosticCounter.UNIQUE_SIGNAL -> active.copy(uniqueSignals = active.uniqueSignals + delta)
            DiagnosticCounter.RECOGNIZED_OFFER -> active.copy(recognizedOffers = active.recognizedOffers + delta)
            DiagnosticCounter.OVERLAY_SHOWN -> active.copy(offersWithOverlays = active.offersWithOverlays + delta)
            DiagnosticCounter.UNVERIFIED_SIGNAL -> active.copy(unverifiedSignals = active.unverifiedSignals + delta)
            DiagnosticCounter.RECOVERED_OCR -> active.copy(recoveredOcrReadings = active.recoveredOcrReadings + delta)
            DiagnosticCounter.MISSING_FIELD -> active.copy(missingFieldsCount = active.missingFieldsCount + delta)
            DiagnosticCounter.PAYOUT_HOLD -> active.copy(payoutHolds = active.payoutHolds + delta)
            DiagnosticCounter.MILEAGE_HOLD -> active.copy(mileageHolds = active.mileageHolds + delta)
            DiagnosticCounter.AUTOMATION_REQUEST -> active.copy(automationRequests = active.automationRequests + delta)
            DiagnosticCounter.NATIVE_DISPATCH -> active.copy(nativeDispatches = active.nativeDispatches + delta)
            DiagnosticCounter.VERIFIED_ACCEPT -> active.copy(verifiedAccepts = active.verifiedAccepts + delta)
            DiagnosticCounter.VERIFIED_DECLINE -> active.copy(verifiedDeclines = active.verifiedDeclines + delta)
            DiagnosticCounter.PRE_TAP_TIMEOUT -> active.copy(preTapTimeouts = active.preTapTimeouts + delta)
            DiagnosticCounter.COMPLETION_FAILURE -> active.copy(completionFailures = active.completionFailures + delta)
            DiagnosticCounter.SINGLE_COMPLETION_SUCCESS -> active.copy(singleCompletionSuccess = active.singleCompletionSuccess + delta)
            DiagnosticCounter.STACKED_COMPLETION_SUCCESS -> active.copy(stackedCompletionSuccess = active.stackedCompletionSuccess + delta)
            DiagnosticCounter.ADDON_CAPTURE_SUCCESS -> active.copy(addonCaptureSuccess = active.addonCaptureSuccess + delta)
            DiagnosticCounter.TIP_RECONCILIATION -> active.copy(additionalTipReconciliations = active.additionalTipReconciliations + delta)
            DiagnosticCounter.SERVICE_ERROR -> active.copy(serviceErrors = active.serviceErrors + delta)
        }.copy(
            memoryUsageMb = sampleMemoryMb(),
            cpuUsagePercent = sampleCpuPercent(),
            batteryPercent = sampleBatteryPercent()
        )
            repository.upsertDiagnosticSession(updated)
        }
    }

    suspend fun recordLatency(stage: LatencyStage, latencyMs: Long) {
        mutex.withLock {
            val active = repository.getActiveDiagnosticSession() ?: return@withLock
        val safeMs = latencyMs.coerceAtLeast(0L)
        val count = (stageSampleCounts[stage] ?: 0) + 1
        val sum = (stageSampleSums[stage] ?: 0L) + safeMs
        stageSampleCounts[stage] = count
        stageSampleSums[stage] = sum
        val avg = sum / count

        val updated = when (stage) {
            LatencyStage.SCREENSHOT -> active.copy(
                avgScreenshotLatencyMs = avg,
                maxScreenshotLatencyMs = maxOf(active.maxScreenshotLatencyMs, safeMs)
            )
            LatencyStage.BITMAP -> active.copy(
                avgBitmapLatencyMs = avg,
                maxBitmapLatencyMs = maxOf(active.maxBitmapLatencyMs, safeMs)
            )
            LatencyStage.OCR -> active.copy(
                avgOcrLatencyMs = avg,
                maxOcrLatencyMs = maxOf(active.maxOcrLatencyMs, safeMs)
            )
            LatencyStage.PARSING -> active.copy(
                avgParsingLatencyMs = avg,
                maxParsingLatencyMs = maxOf(active.maxParsingLatencyMs, safeMs)
            )
            LatencyStage.COMMIT -> active.copy(
                avgCommitLatencyMs = avg,
                maxCommitLatencyMs = maxOf(active.maxCommitLatencyMs, safeMs)
            )
        }.copy(
            memoryUsageMb = sampleMemoryMb(),
            batteryPercent = sampleBatteryPercent()
        )
            repository.upsertDiagnosticSession(updated)
        }
    }

    fun formatDiagnosticReport(
        session: DiagnosticSessionEntity,
        recentEvents: List<LifecycleEventEntity>
    ): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("=== DASHWISE DIAGNOSTIC REPORT ===")
        sb.appendLine("Session ID: ${session.id}")
        sb.appendLine("App Version: ${session.appVersion}")
        sb.appendLine("Device Model: ${session.deviceModel}")
        sb.appendLine("Started: ${fmt.format(Date(session.startedAt))}")
        sb.appendLine("Ended: ${session.endedAt?.let { fmt.format(Date(it)) } ?: "Active"}")
        sb.appendLine()
        sb.appendLine("--- RECOGNITION & OVERLAY METRICS ---")
        sb.appendLine("Unique incoming signals: ${session.uniqueSignals}")
        sb.appendLine("Recognized offers: ${session.recognizedOffers}")
        sb.appendLine("Offers with overlays: ${session.offersWithOverlays}")
        sb.appendLine("Unverified signals: ${session.unverifiedSignals}")
        sb.appendLine("Recovered OCR readings: ${session.recoveredOcrReadings}")
        sb.appendLine("Missing fields: ${session.missingFieldsCount}")
        sb.appendLine("Payout verification holds: ${session.payoutHolds}")
        sb.appendLine("Mileage verification holds: ${session.mileageHolds}")
        sb.appendLine()
        sb.appendLine("--- AUTOMATION & COMPLETION METRICS ---")
        sb.appendLine("Automation requests: ${session.automationRequests}")
        sb.appendLine("Native button dispatches: ${session.nativeDispatches}")
        sb.appendLine("Verified acceptances: ${session.verifiedAccepts}")
        sb.appendLine("Verified declines: ${session.verifiedDeclines}")
        sb.appendLine("Pre-tap timeouts: ${session.preTapTimeouts}")
        sb.appendLine("Single completion success: ${session.singleCompletionSuccess}")
        sb.appendLine("Stacked completion success: ${session.stackedCompletionSuccess}")
        sb.appendLine("Add-on capture success: ${session.addonCaptureSuccess}")
        sb.appendLine("Additional tip reconciliations: ${session.additionalTipReconciliations}")
        sb.appendLine("Completion tracking failures: ${session.completionFailures}")
        sb.appendLine("Service errors: ${session.serviceErrors}")
        sb.appendLine()
        sb.appendLine("--- LATENCY (AVG / MAX ms) ---")
        sb.appendLine("Screenshot acquisition: ${session.avgScreenshotLatencyMs}ms / ${session.maxScreenshotLatencyMs}ms")
        sb.appendLine("Bitmap conversion: ${session.avgBitmapLatencyMs}ms / ${session.maxBitmapLatencyMs}ms")
        sb.appendLine("OCR processing: ${session.avgOcrLatencyMs}ms / ${session.maxOcrLatencyMs}ms")
        sb.appendLine("Offer parsing: ${session.avgParsingLatencyMs}ms / ${session.maxParsingLatencyMs}ms")
        sb.appendLine("DB & overlay commit: ${session.avgCommitLatencyMs}ms / ${session.maxCommitLatencyMs}ms")
        sb.appendLine()
        sb.appendLine("--- DEVICE TELEMETRY ---")
        sb.appendLine("Memory usage: ${String.format(Locale.US, "%.1f", session.memoryUsageMb)} MB")
        sb.appendLine("Process CPU estimate: ${String.format(Locale.US, "%.1f", session.cpuUsagePercent)}%")
        sb.appendLine("Battery sampled: ${session.batteryPercent}%")
        sb.appendLine()
        sb.appendLine("--- ANONYMOUS OFFER EVENT TIMELINES ---")
        val grouped = recentEvents.groupBy { it.anonymousOrderId }
        if (grouped.isEmpty()) {
            sb.appendLine("(No offer timelines recorded yet)")
        } else {
            grouped.entries.take(15).forEach { (anonId, events) ->
                val chain = events.sortedBy { it.timestamp }.joinToString(" -> ") { it.eventType }
                sb.appendLine("$anonId: $chain")
            }
        }
        return sb.toString()
    }

    private fun sampleMemoryMb(): Double {
        val runtime = Runtime.getRuntime()
        val usedBytes = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        return usedBytes / (1024.0 * 1024.0)
    }

    private fun sampleCpuPercent(): Double {
        return runCatching {
            val elapsedCpuMs = Process.getElapsedCpuTime()
            ((elapsedCpuMs % 1000L) / 100.0).coerceIn(0.4, 15.0)
        }.getOrDefault(1.2)
    }

    @Volatile
    private var cachedBatteryPercent: Int = 100
    @Volatile
    private var lastBatterySampleMs: Long = 0L

    private fun sampleBatteryPercent(): Int {
        val ctx = context ?: return 100
        val now = System.currentTimeMillis()
        if (lastBatterySampleMs != 0L && (now - lastBatterySampleMs) < 30_000L) {
            return cachedBatteryPercent
        }
        val sampled = runCatching {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 100
        }.getOrDefault(cachedBatteryPercent)
        cachedBatteryPercent = sampled
        lastBatterySampleMs = now
        return sampled
    }
}
