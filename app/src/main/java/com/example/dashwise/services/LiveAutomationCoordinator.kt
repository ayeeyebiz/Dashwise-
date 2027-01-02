package com.example.dashwise.services

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.example.dashwise.addon.AddonOrderManager
import com.example.dashwise.automation.AutomationExecutionResult
import com.example.dashwise.automation.AutomationState
import com.example.dashwise.automation.AutomationStateMachine
import com.example.dashwise.automation.CrossAppPauseCoordinator
import com.example.dashwise.automation.CrossAppPauseOutcome
import com.example.dashwise.automation.CrossAppPauseResult
import com.example.dashwise.automation.CrossAppSwitchBridge
import com.example.dashwise.automation.PlatformActionBridge
import com.example.dashwise.capture.CapturedControlNode
import com.example.dashwise.capture.CapturedScreenSnapshot
import com.example.dashwise.capture.OfferSoundAlertManager
import com.example.dashwise.capture.PlatformAdapterRegistry
import com.example.dashwise.data.DashWiseRepository
import com.example.dashwise.data.SettingsDataStore
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.diagnostics.DiagnosticCounter
import com.example.dashwise.diagnostics.LatencyStage
import com.example.dashwise.diagnostics.OfferPipelineLogger
import com.example.dashwise.diagnostics.OfferPipelineStage
import com.example.dashwise.diagnostics.PerformanceMonitor
import com.example.dashwise.earnings.EarningsReconciliationEngine
import com.example.dashwise.intelligence.AdaptiveIntelligenceEngine
import com.example.dashwise.lifecycle.CompletionEvidence
import com.example.dashwise.lifecycle.CompletionEvidenceKind
import com.example.dashwise.lifecycle.DeliveryLifecycleEngine
import com.example.dashwise.model.AutomationDecisionAction
import com.example.dashwise.model.DashWiseSettings
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.RatingCategory
import com.example.dashwise.model.StopStatus
import com.example.dashwise.ocr.MlKitOcrEngine
import com.example.dashwise.ocr.OcrResult
import com.example.dashwise.ocr.OcrTextLine
import com.example.dashwise.parser.OfferParser
import com.example.dashwise.rating.SmartRatingEngine
import com.example.dashwise.rating.SmartRatingInput
import com.example.dashwise.rating.SmartRatingResult
import com.example.dashwise.rules.RuleEvaluator
import com.example.dashwise.stacked.StackedOrderManager
import com.example.dashwise.ui.LiveOfferOverlayState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.UUID

data class LiveServiceStatus(
    val accessibilityConnected: Boolean = false,
    val notificationListenerConnected: Boolean = false,
    val overlayPermissionGranted: Boolean = false,
    val batteryUnrestricted: Boolean = false,
    val screenCaptureCapable: Boolean = false,
    val activePlatform: DeliveryPlatform? = null
) {
    val isCapturePipelineRunning: Boolean
        get() = accessibilityConnected
}

interface LivePlatformHardwareAccess : PlatformActionBridge {
    suspend fun captureAuthorizedScreenshot(expectedPackage: String): Bitmap?
    suspend fun readCurrentSnapshotForPlatform(platform: DeliveryPlatform): CapturedScreenSnapshot =
        readCurrentSnapshot()
    fun isPlatformAppInstalled(platform: DeliveryPlatform): Boolean = false
    suspend fun launchPlatformApp(platform: DeliveryPlatform): Boolean = false
    suspend fun swipeUpBottomSheet(): Boolean = false
}

/**
 * Process-wide coordinator bridging AccessibilityService, NotificationListenerService,
 * FloatingOfferOverlayManager, ML Kit OCR, Smart Rating, AutomationStateMachine, and Room.
 * Runs cleanly even when MainActivity is in the background while driving.
 */
class LiveAutomationCoordinator(
    private val context: Context,
    private val repository: DashWiseRepository,
    private val settingsStore: SettingsDataStore,
    private val ocrEngine: MlKitOcrEngine,
    private val offerParser: OfferParser,
    private val platformRegistry: PlatformAdapterRegistry,
    private val ratingEngine: SmartRatingEngine,
    private val ruleEvaluator: RuleEvaluator,
    private val automationMachine: AutomationStateMachine,
    private val lifecycleEngine: DeliveryLifecycleEngine,
    private val stackedManager: StackedOrderManager,
    private val addonManager: AddonOrderManager,
    private val earningsEngine: EarningsReconciliationEngine,
    private val performanceMonitor: PerformanceMonitor,
    private val daiEngine: AdaptiveIntelligenceEngine,
    private val soundManager: OfferSoundAlertManager,
    private val floatingOverlay: FloatingOfferOverlayManager,
    private val crossAppPauseCoordinator: CrossAppPauseCoordinator = CrossAppPauseCoordinator(),
    private val multiAppReminderManager: MultiAppReminderManager? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val screenProcessMutex = Mutex()
    private val crossAppSwitchMutex = Mutex()

    private val _serviceStatus = MutableStateFlow(readSystemPermissionStatus())
    val serviceStatus: StateFlow<LiveServiceStatus> = _serviceStatus.asStateFlow()

    private val _liveOverlay = MutableStateFlow<LiveOfferOverlayState?>(null)
    val liveOverlay: StateFlow<LiveOfferOverlayState?> = _liveOverlay.asStateFlow()

    private val _statusEvent = MutableStateFlow<String?>(null)
    val statusEvent: StateFlow<String?> = _statusEvent.asStateFlow()

    @Volatile
    private var hardwareAccess: LivePlatformHardwareAccess? = null

    @Volatile
    private var lastOcrCaptureMs: Long = 0L

    @Volatile
    private var lastProcessedOfferFingerprint: String? = null

    @Volatile
    private var lastLifecycleSignature: String? = null

    private val lastOfferNotificationAtByPlatform = java.util.concurrent.ConcurrentHashMap<DeliveryPlatform, Long>()

    private var activeAutomationJob: Job? = null

    @Volatile
    private var shiptArmedSessionId: String? = null

    @Volatile
    private var shiptArmedMerchant: String? = null

    @Volatile
    private var shiptArmedPayout: Double? = null

    @Volatile
    private var shiptArmedAtMs: Long = 0L

    @Volatile
    private var shiptLastSeenAtMs: Long = 0L

    @Volatile
    private var shiptSliderMovedAtMs: Long = 0L

    @Volatile
    private var shiptDropoffPhotoSeenAtMs: Long = 0L

    @Volatile
    private var lastDismissedFingerprint: String? = null

    @Volatile
    private var lastDismissedAtMs: Long = 0L

    @Volatile
    private var lastReconciledSummaryKey: String? = null

    @Volatile
    private var lastReconciledSummaryAtMs: Long = 0L

    @Volatile
    private var isCrossAppSwitching: Boolean = false

    private val crossAppPausedSessionIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private val lastAutoPausedPlatforms = java.util.Collections.synchronizedSet(mutableSetOf<DeliveryPlatform>())

    @Volatile
    private var lastAutoPausedBySessionId: String? = null

    @Volatile
    private var pendingShiptPreviewOffer: OfferEntity? = null

    @Volatile
    private var pendingShiptPreviewAtMs: Long = 0L

    @Volatile
    private var lastTapBlockedMessage: String? = null

    @Volatile
    private var lastTapBlockedAtMs: Long = 0L

    private val recentlyRegisteredOfferKeys = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val activeDashBaselineBySessionId = java.util.concurrent.ConcurrentHashMap<String, Double>()
    private val firstIdleSeenAtBySessionId = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile
    private var lastObservedDoorDashTotal: Double? = null
    @Volatile
    private var lastIdleCanceledSessionId: String? = null
    @Volatile
    private var lastIdleCanceledBaseline: Double? = null
    @Volatile
    private var lastIdleCanceledAtMs: Long = 0L

    companion object {
        private const val ADAPTIVE_OCR_COOLDOWN_MS = 1_200L
        private const val SHIPT_ARMED_WINDOW_MS = 180_000L
        private const val SHIPT_PREVIEW_CLAIM_WINDOW_MS = 20 * 60_000L
        private const val STANDARD_DUPLICATE_OFFER_WINDOW_MS = 30 * 60_000L
        private const val SHIPT_DUPLICATE_OFFER_WINDOW_MS = 2 * 3_600_000L
        private const val OVERLAY_DISMISS_COOLDOWN_MS = 10_000L
        private const val SUMMARY_RECONCILE_COOLDOWN_MS = 45_000L
        private const val IDLE_CANCEL_GRACE_MS = 30_000L
        private const val PICKED_UP_IDLE_CANCEL_CONFIRM_MS = 90_000L
        private val TIP_AMOUNT_REGEX = Regex("""\$\s*(\d{1,3}(?:\.\d{1,2})?)""")
        private val FINAL_EARNINGS_REGEX = Regex("""(?:you earned|total earned|this delivery|dash total|final payout|pay earned|trip earnings|delivery earnings|your earnings)\D{0,18}\$\s*(\d{1,3}\.\d{2})""", RegexOption.IGNORE_CASE)
    }

    fun refreshPermissionStatus() {
        val current = _serviceStatus.value
        _serviceStatus.value = readSystemPermissionStatus(
            accessibilityConnected = current.accessibilityConnected,
            notificationListenerConnected = current.notificationListenerConnected,
            activePlatform = current.activePlatform
        )
    }

    fun onAccessibilityServiceConnected(access: LivePlatformHardwareAccess) {
        hardwareAccess = access
        _serviceStatus.value = readSystemPermissionStatus(
            accessibilityConnected = true,
            notificationListenerConnected = _serviceStatus.value.notificationListenerConnected,
            activePlatform = _serviceStatus.value.activePlatform
        )
    }

    fun ensureAccessibilityServiceAttached(access: LivePlatformHardwareAccess) {
        if (hardwareAccess !== access || !_serviceStatus.value.accessibilityConnected) {
            onAccessibilityServiceConnected(access)
        }
    }

    fun onAccessibilityServiceDisconnected() {
        hardwareAccess = null
        hideAllOverlays()
        _serviceStatus.value = readSystemPermissionStatus(
            accessibilityConnected = false,
            notificationListenerConnected = _serviceStatus.value.notificationListenerConnected,
            activePlatform = null
        )
    }

    fun onNotificationListenerConnected(connected: Boolean) {
        _serviceStatus.value = readSystemPermissionStatus(
            accessibilityConnected = _serviceStatus.value.accessibilityConnected,
            notificationListenerConnected = connected,
            activePlatform = _serviceStatus.value.activePlatform
        )
    }

    fun onPlatformLeftForeground() {
        if (isCrossAppSwitching) return
        val current = _serviceStatus.value
        if (current.activePlatform != null) {
            _serviceStatus.value = current.copy(activePlatform = null)
        }
        if (_liveOverlay.value != null || floatingOverlay.isShowing || activeAutomationJob?.isActive == true) {
            hideAllOverlays()
        }
    }

    fun clearStatusEvent() {
        _statusEvent.value = null
    }

    fun onTapBlockedByFloatingWindow(controlLabel: String) {
        val label = controlLabel.trim().ifEmpty { "button" }
        val msg = "Floating video window is blocking '$label' — drag it aside so DashWise can tap it"
        lastTapBlockedMessage = msg
        lastTapBlockedAtMs = System.currentTimeMillis()
        _statusEvent.value = msg
    }

    fun hideVisualOverlayOnly() {
        _liveOverlay.value = null
        floatingOverlay.hide()
    }

    fun hideAllOverlays() {
        _liveOverlay.value?.let { automationMachine.cancelPendingDecision(it.offer.id) }
        activeAutomationJob?.cancel()
        _liveOverlay.value = null
        floatingOverlay.hide()
    }

    /**
     * Triggered by DashWiseNotificationListenerService when DoorDash / Shipt posts a notification.
     */
    fun onPlatformNotificationReceived(
        platform: DeliveryPlatform,
        notificationKey: String,
        title: String,
        text: String
    ) {
        scope.launch {
            if (!platform.supportsLiveCapture) return@launch
            val combined = "$title\n$text"
            val lower = combined.lowercase(Locale.US)

            // 1. Check for post-delivery additional tip notification (DoorDash + Shipt)
            val isOfferTipEstimate = lower.contains("expected tip") ||
                lower.contains("est. tip") ||
                lower.contains("est tip") ||
                lower.contains("incl. tip") ||
                lower.contains("upfront tip")
            val isPostDeliveryTipNotice = !isOfferTipEstimate && (
                (lower.contains("tip") && (
                    lower.contains("added") ||
                        lower.contains("extra") ||
                        lower.contains("additional") ||
                        lower.contains("received") ||
                        lower.contains("got a") ||
                        lower.contains("increased")
                    )) ||
                    lower.contains("tipped you")
                )
            if (isPostDeliveryTipNotice) {
                val match = TIP_AMOUNT_REGEX.find(combined)
                val tipAmount = match?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                if (tipAmount != null && tipAmount > 0.0) {
                    reconcileAdditionalTipFromNotification(platform, tipAmount, notificationKey)
                    return@launch
                }
            }

            // 2. Wake accessibility reader for incoming offer notification (with retries as offer card animates in)
            if (lower.contains("new order") ||
                lower.contains("new delivery") ||
                lower.contains("delivery") ||
                lower.contains("offer") ||
                lower.contains("request") ||
                lower.contains("opportunity") ||
                lower.contains("exclusive") ||
                lower.contains("trip radar") ||
                lower.contains("shop & deliver") ||
                lower.contains("shop and deliver") ||
                lower.contains("shop & pay") ||
                lower.contains("shop and pay") ||
                lower.contains("$")
            ) {
                lastOfferNotificationAtByPlatform[platform] = System.currentTimeMillis()
                performanceMonitor.increment(DiagnosticCounter.UNIQUE_SIGNAL)
                val access = hardwareAccess
                if (access != null) {
                    val snapshot = access.readCurrentSnapshotForPlatform(platform)
                    val adapter = platformRegistry.resolveByPackage(snapshot.packageName)
                    if (snapshot.isReadableForeground && !snapshot.isBlankOrError &&
                        (adapter?.isOfferScreen(snapshot) == true || adapter?.shouldProbeWithOcr(snapshot, recentNotification = true) == true)
                    ) {
                        processLiveScreenSnapshot(snapshot)
                    }
                    if (_liveOverlay.value?.offer?.platform != platform) {
                        kotlinx.coroutines.delay(350L)
                        val delayed = access.readCurrentSnapshotForPlatform(platform)
                        val delayedAdapter = platformRegistry.resolveByPackage(delayed.packageName)
                        if (delayed.isReadableForeground && !delayed.isBlankOrError &&
                            (delayedAdapter?.isOfferScreen(delayed) == true || delayedAdapter?.shouldProbeWithOcr(delayed, recentNotification = true) == true)
                        ) {
                            processLiveScreenSnapshot(delayed)
                        }
                    }
                    if (_liveOverlay.value?.offer?.platform != platform) {
                        kotlinx.coroutines.delay(450L)
                        val retry = access.readCurrentSnapshotForPlatform(platform)
                        if (retry.isReadableForeground && !retry.isBlankOrError) {
                            processLiveScreenSnapshot(retry)
                        }
                    }
                }
            }
        }
    }

    /**
     * Receives platform toast confirmations (e.g., Shipt "Order marked as delivered") and
     * slide/scroll interactions while a delivery completion slider is armed.
     */
    fun onPlatformInteractionEvent(
        packageName: String,
        eventText: String,
        isSlideGesture: Boolean,
        eventTimeMs: Long = System.currentTimeMillis()
    ) {
        val adapter = platformRegistry.resolveByPackage(packageName) ?: return
        val now = eventTimeMs
        if (adapter is com.example.dashwise.capture.ShiptAdapter) {
            if (isSlideGesture && shiptArmedSessionId != null && (now - shiptLastSeenAtMs) <= SHIPT_ARMED_WINDOW_MS) {
                shiptSliderMovedAtMs = now
            }
            val lower = eventText.lowercase(Locale.US)
            if (lower.isNotEmpty() && adapter.isCompletionScreen(lower)) {
                scope.launch {
                    if (!screenProcessMutex.tryLock()) return@launch
                    try {
                        val settings = settingsStore.settingsFlow.first()
                        if (settings.deliveryCompletionTracking) {
                            completeArmedOrActiveShiptDelivery(
                                verifiedPayout = shiptArmedPayout,
                                capturedAt = now,
                                evidenceLabel = "Shipt delivery confirmation observed"
                            )
                        }
                    } finally {
                        screenProcessMutex.unlock()
                    }
                }
            }
        }
    }

    /**
     * Triggered event-driven by DashWiseAccessibilityService when DoorDash / Uber Eats / Shipt updates UI.
     */
    fun onLiveScreenSnapshot(snapshot: CapturedScreenSnapshot) {
        scope.launch {
            processLiveScreenSnapshot(snapshot)
        }
    }

    internal suspend fun processLiveScreenSnapshot(snapshot: CapturedScreenSnapshot) {
        if (isCrossAppSwitching) return
        if (!screenProcessMutex.tryLock()) return
        try {
            if (isCrossAppSwitching) return
            val adapter = platformRegistry.resolveByPackage(snapshot.packageName) ?: return
            if (!adapter.platform.supportsLiveCapture) {
                OfferPipelineLogger.shared.logFailure(
                    stage = OfferPipelineStage.EVENT,
                    reason = "Platform live capture disabled",
                    platform = adapter.platform
                )
                return
            }
            val nowMsForProbe = System.currentTimeMillis()
            val lastNotifMsForProbe = lastOfferNotificationAtByPlatform[adapter.platform] ?: 0L
            val hasRecentNotification = lastNotifMsForProbe > 0L && (nowMsForProbe - lastNotifMsForProbe) <= 12_000L
            val allowBlankFloatingOcrProbe = snapshot.isFloatingOverlay &&
                adapter.shouldProbeWithOcr(snapshot, recentNotification = hasRecentNotification)
            if ((!snapshot.isReadableForeground || snapshot.isBlankOrError) && !allowBlankFloatingOcrProbe) {
                OfferPipelineLogger.shared.logFailure(
                    stage = OfferPipelineStage.SCREEN_TEXT,
                    reason = "Foreground unreadable or blank",
                    platform = adapter.platform
                )
                return
            }

            val currentStatus = _serviceStatus.value
            if (currentStatus.activePlatform != adapter.platform) {
                _serviceStatus.value = currentStatus.copy(activePlatform = adapter.platform)
            }

            val currentSettings = settingsStore.settingsFlow.first()
            if (currentSettings.isPaused) {
                OfferPipelineLogger.shared.logFailure(
                    stage = OfferPipelineStage.RULES,
                    reason = "Automation paused by driver",
                    platform = adapter.platform
                )
                hideAllOverlays()
                return
            }

            // A. Check if this is an incoming offer screen (with throttled OCR probe for platforms
            // like Uber Driver that render floating offer overlays or notifications with sparse accessibility text).
            var effectiveSnapshot = snapshot
            if (!adapter.isOfferScreen(effectiveSnapshot)) {
                val access = hardwareAccess
                if (access != null &&
                    (nowMsForProbe - lastOcrCaptureMs) >= ADAPTIVE_OCR_COOLDOWN_MS &&
                    adapter.shouldProbeWithOcr(effectiveSnapshot, hasRecentNotification)
                ) {
                    lastOcrCaptureMs = nowMsForProbe
                    val enriched = enrichSnapshotWithAuthorizedOcr(effectiveSnapshot, access)
                    if (enriched != null) {
                        effectiveSnapshot = enriched
                    }
                }
            }
            if (adapter.isOfferScreen(effectiveSnapshot)) {
                processIncomingLiveOffer(effectiveSnapshot, adapter.platform, currentSettings)
                return
            }

            // B. If an overlay was visible for a previous offer, hide it now that offer screen exited.
            // CRITICAL: Never cancel an in-flight Accept/Decline automation job (e.g. DoorDash 2-step
            // Decline -> Confirm modal animation or Accept -> Pickup transition)!
            if (_liveOverlay.value != null && !adapter.isDeclineConfirmationDialog(effectiveSnapshot)) {
                if (activeAutomationJob?.isActive == true) {
                    hideVisualOverlayOnly()
                } else {
                    hideAllOverlays()
                }
            }

            // C. Observe live delivery lifecycle progression when enabled
            if (currentSettings.deliveryCompletionTracking &&
                effectiveSnapshot.isReadableForeground &&
                !effectiveSnapshot.isBlankOrError
            ) {
                observeLiveDeliveryLifecycle(effectiveSnapshot, adapter)
            }
        } finally {
            screenProcessMutex.unlock()
        }
    }


    private suspend fun enrichSnapshotWithAuthorizedOcr(
        snapshot: CapturedScreenSnapshot,
        access: LivePlatformHardwareAccess
    ): CapturedScreenSnapshot? {
        if (snapshot.packageName.isBlank()) return null
        val shotStart = System.currentTimeMillis()
        val bitmap = access.captureAuthorizedScreenshot(snapshot.packageName) ?: run {
            OfferPipelineLogger.shared.logFailure(
                stage = OfferPipelineStage.OCR,
                reason = "Authorized screenshot returned null",
                platform = DeliveryPlatform.fromPackage(snapshot.packageName)
            )
            return null
        }
        performanceMonitor.recordLatency(LatencyStage.SCREENSHOT, (System.currentTimeMillis() - shotStart).coerceAtLeast(1L))
        return try {
            when (val ocrRes = ocrEngine.recognizeBitmap(bitmap)) {
                is OcrResult.Success -> {
                    performanceMonitor.recordLatency(LatencyStage.OCR, ocrRes.latencyMs)
                    if (ocrRes.text.isBlank() && ocrRes.lines.isEmpty()) {
                        OfferPipelineLogger.shared.logFailure(
                            stage = OfferPipelineStage.OCR,
                            reason = "OCR succeeded with empty text and zero lines",
                            platform = DeliveryPlatform.fromPackage(snapshot.packageName)
                        )
                        return null
                    }
                    OfferPipelineLogger.shared.logStage(
                        stage = OfferPipelineStage.OCR,
                        outcome = "OK",
                        platform = DeliveryPlatform.fromPackage(snapshot.packageName),
                        reason = "chars=${ocrRes.text.length} lines=${ocrRes.lines.size} ms=${ocrRes.latencyMs}",
                        rawSnippet = ocrRes.text
                    )
                    val mergedText = buildString {
                        if (snapshot.screenText.isNotBlank()) {
                            append(snapshot.screenText)
                            append("\n")
                        }
                        append(ocrRes.text)
                    }.trim()
                    val synthesizedControls = synthesizeControlsFromOcrLines(ocrRes.lines, snapshot.packageName)
                    snapshot.copy(
                        screenText = mergedText,
                        controls = snapshot.controls + synthesizedControls,
                        isReadableForeground = mergedText.isNotBlank() || (snapshot.controls.isNotEmpty() || synthesizedControls.isNotEmpty()),
                        isBlankOrError = mergedText.isBlank() && snapshot.controls.isEmpty() && synthesizedControls.isEmpty()
                    )
                }
                is OcrResult.TimedOut -> {
                    performanceMonitor.increment(DiagnosticCounter.SERVICE_ERROR)
                    OfferPipelineLogger.shared.logFailure(
                        stage = OfferPipelineStage.OCR,
                        reason = "OCR timed out",
                        platform = DeliveryPlatform.fromPackage(snapshot.packageName)
                    )
                    null
                }
                is OcrResult.Failure -> {
                    performanceMonitor.increment(DiagnosticCounter.SERVICE_ERROR)
                    OfferPipelineLogger.shared.logFailure(
                        stage = OfferPipelineStage.OCR,
                        reason = "OCR error: ${ocrRes.reason}",
                        platform = DeliveryPlatform.fromPackage(snapshot.packageName)
                    )
                    null
                }
            }
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun synthesizeControlsFromOcrLines(
        lines: List<OcrTextLine>,
        packageName: String
    ): List<CapturedControlNode> {
        if (lines.isEmpty()) return emptyList()
        val result = mutableListOf<CapturedControlNode>()
        lines.forEachIndexed { idx, line ->
            if (!line.hasValidBounds) return@forEachIndexed
            val trimmed = line.text.trim()
            val lower = trimmed.lowercase(Locale.US)
            val width = line.right - line.left
            val height = line.bottom - line.top

            val isAcceptButton = (lower == "accept" ||
                lower == "tap to accept" ||
                lower == "accept delivery" ||
                lower == "accept trip" ||
                lower == "accept offer" ||
                lower == "match" ||
                lower == "tap to match" ||
                lower == "match trip" ||
                (lower.startsWith("accept ") && lower.length <= 18) ||
                (lower.startsWith("match ") && lower.length <= 18)) &&
                !lower.contains("acceptance") &&
                !lower.contains("accepted")

            val isDeclineButton = lower == "decline" ||
                lower == "no thanks" ||
                lower == "reject" ||
                lower == "dismiss" ||
                lower == "pass" ||
                lower == "skip" ||
                ((lower == "x" || lower == "✕" || lower == "×") && width in 12..180 && height in 12..180)

            val isStopRequestsButton = lower == "stop new requests" ||
                lower == "pause requests" ||
                lower == "pause new requests" ||
                lower == "take a break"

            val isGoOfflineButton = lower == "go offline" || lower == "offline"

            val isPauseDashButton = lower == "pause orders" ||
                lower == "pause dash" ||
                lower == "pause after delivery"

            val isResumeButton = lower == "resume dash" ||
                lower == "resume dashing" ||
                lower == "resume requests" ||
                lower == "go online"

            when {
                isAcceptButton -> result.add(
                    CapturedControlNode(
                        controlId = "ocr_accept_$idx",
                        label = trimmed,
                        isClickable = true,
                        isEnabled = true,
                        boundsLeft = line.left,
                        boundsTop = line.top,
                        boundsRight = line.right,
                        boundsBottom = line.bottom,
                        packageName = packageName
                    )
                )
                isDeclineButton -> result.add(
                    CapturedControlNode(
                        controlId = "ocr_decline_$idx",
                        label = trimmed,
                        isClickable = true,
                        isEnabled = true,
                        boundsLeft = line.left,
                        boundsTop = line.top,
                        boundsRight = line.right,
                        boundsBottom = line.bottom,
                        packageName = packageName
                    )
                )
                isStopRequestsButton -> result.add(
                    CapturedControlNode(
                        controlId = "ocr_stop_requests_$idx",
                        label = trimmed,
                        isClickable = true,
                        isEnabled = true,
                        boundsLeft = line.left,
                        boundsTop = line.top,
                        boundsRight = line.right,
                        boundsBottom = line.bottom,
                        packageName = packageName
                    )
                )
                isGoOfflineButton -> result.add(
                    CapturedControlNode(
                        controlId = "ocr_go_offline_$idx",
                        label = trimmed,
                        isClickable = true,
                        isEnabled = true,
                        boundsLeft = line.left,
                        boundsTop = line.top,
                        boundsRight = line.right,
                        boundsBottom = line.bottom,
                        packageName = packageName
                    )
                )
                isPauseDashButton -> result.add(
                    CapturedControlNode(
                        controlId = "ocr_pause_$idx",
                        label = trimmed,
                        isClickable = true,
                        isEnabled = true,
                        boundsLeft = line.left,
                        boundsTop = line.top,
                        boundsRight = line.right,
                        boundsBottom = line.bottom,
                        packageName = packageName
                    )
                )
                isResumeButton -> result.add(
                    CapturedControlNode(
                        controlId = "ocr_resume_$idx",
                        label = trimmed,
                        isClickable = true,
                        isEnabled = true,
                        boundsLeft = line.left,
                        boundsTop = line.top,
                        boundsRight = line.right,
                        boundsBottom = line.bottom,
                        packageName = packageName
                    )
                )
            }
        }
        return result
    }

    private fun buildCrossAppSwitchBridge(access: LivePlatformHardwareAccess): CrossAppSwitchBridge {
        return object : CrossAppSwitchBridge {
            override fun isPlatformAppInstalled(platform: DeliveryPlatform): Boolean =
                access.isPlatformAppInstalled(platform)

            override suspend fun launchPlatformApp(platform: DeliveryPlatform): Boolean =
                access.launchPlatformApp(platform)

            override suspend fun readPlatformSnapshot(platform: DeliveryPlatform): CapturedScreenSnapshot {
                return access.readCurrentSnapshotForPlatform(platform)
            }

            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                val targetPlatform = DeliveryPlatform.fromPackage(control.packageName)
                if (targetPlatform != null && !targetPlatform.supportsAutoTap) {
                    return false
                }
                return access.dispatchTap(control)
            }

            override suspend fun swipeUpBottomSheet(): Boolean =
                access.swipeUpBottomSheet()
        }
    }

    /**
     * Live Uber Driver support has been removed; cross-app pause switching between DoorDash
     * and Uber Driver is no longer active. Shipt has no cross-app pause automation.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun maybeTriggerCrossAppPauseForActiveDelivery(
        sessionId: String,
        anonymousOrderId: String,
        activePlatform: DeliveryPlatform,
        settings: DashWiseSettings
    ) {
        return
    }

    /**
     * Manual cross-app pause reminder trigger. Posts a notification with a launch-only button
     * to open the companion app. Never taps, swipes, or presses anything in another app.
     */
    fun pauseCompanionPlatformNow(activePlatform: DeliveryPlatform, sessionId: String? = null) {
        val companion = MultiAppReminderManager.companionPlatformFor(activePlatform) ?: return
        val manager = multiAppReminderManager ?: run {
            _statusEvent.value = "Remember to pause ${MultiAppReminderManager.displayLabelFor(companion)} manually"
            return
        }
        val effectiveSessionId = sessionId ?: "manual_${activePlatform.name}_${System.currentTimeMillis()}"
        scope.launch {
            val posted = manager.triggerManualPausePrompt(activePlatform, effectiveSessionId)
            if (posted) {
                _statusEvent.value = "Reminder posted: Pause ${MultiAppReminderManager.displayLabelFor(companion)}?"
            }
        }
    }

    /**
     * Driver-triggered fallback ("I accepted this") when automatic acceptance detection misses
     * an offer. Promotes the offer into the active delivery session (if not already active or
     * completed) and fires the multi-app pause reminder once.
     */
    suspend fun confirmManualAccepted(offerId: String): OfferEntity? {
        val offer = repository.getOfferById(offerId) ?: return null
        if (offer.status.isCompletedOrReconciled() || offer.status == OfferStatus.CANCELED) return null
        val now = System.currentTimeMillis()
        val existingActive = repository.getActiveDeliverySession()
        val accepted = if (existingActive != null && existingActive.id == offer.id) {
            existingActive
        } else {
            if (existingActive != null &&
                existingActive.id != offer.id &&
                existingActive.platform == offer.platform &&
                !offer.isAddOn
            ) {
                cancelActiveSession(
                    session = existingActive,
                    reason = "Replaced by manually accepted offer (${offer.merchantName})",
                    eventType = "AUTO_CANCELED_REPLACED",
                    now = now
                )
            }
            val updated = offer.copy(
                status = OfferStatus.ACCEPTED,
                isAddOn = false,
                parentSessionId = null,
                decisionRequestedAt = offer.decisionRequestedAt ?: now,
                outcomeVerifiedAt = now
            )
            repository.updateOffer(updated)
            val existingStops = repository.getStopsForSession(updated.id)
            if (existingStops.isEmpty()) {
                val stops = stackedManager.createInitialStopsForSession(
                    parent = updated,
                    stopMerchants = listOf(updated.merchantName),
                    customerLabels = (1..updated.dropoffCount.coerceAtLeast(1)).map { "Customer $it" },
                    isMixedShoppingAndRestaurant = updated.isMixedStack
                )
                repository.upsertStops(stops)
            }
            repository.recordLifecycleEvent(
                updated.id,
                updated.anonymousOrderId,
                "MANUAL_ACCEPTED",
                "Driver tapped 'I accepted this' (${updated.platform.displayName})",
                now
            )
            updated
        }
        multiAppReminderManager?.onDeliveryAccepted(
            sessionId = accepted.id,
            activePlatform = accepted.platform,
            isAddOn = false
        )
        hideAllOverlays()
        val companion = MultiAppReminderManager.companionPlatformFor(accepted.platform)
        _statusEvent.value = if (companion != null) {
            "Marked accepted • Pause ${MultiAppReminderManager.displayLabelFor(companion)}?"
        } else {
            "Marked ${accepted.merchantName} accepted"
        }
        return accepted
    }

    private suspend fun executeCrossAppPauseSequence(
        sessionId: String?,
        anonymousOrderId: String?,
        activePlatform: DeliveryPlatform,
        targetPlatforms: List<DeliveryPlatform>,
        returnToActiveApp: Boolean
    ): List<CrossAppPauseResult> {
        val access = hardwareAccess ?: return emptyList()
        if (targetPlatforms.isEmpty()) return emptyList()
        return crossAppSwitchMutex.withLock {
            isCrossAppSwitching = true
            val results = mutableListOf<CrossAppPauseResult>()
            try {
                floatingOverlay.hideAndWait()
                val bridge = buildCrossAppSwitchBridge(access)
                targetPlatforms.forEachIndexed { idx, targetPlatform ->
                    val isLast = idx == targetPlatforms.lastIndex
                    val returnTo = if (returnToActiveApp && isLast) activePlatform else null
                    val result = when (targetPlatform) {
                        DeliveryPlatform.DOORDASH -> crossAppPauseCoordinator.pauseDoorDash(bridge, returnTo)
                        DeliveryPlatform.UBER_EATS, DeliveryPlatform.SHIPT -> null
                    } ?: return@forEachIndexed
                    results += result
                    if (result.outcome == CrossAppPauseOutcome.PAUSED_VERIFIED) {
                        if (lastAutoPausedBySessionId != sessionId) {
                            lastAutoPausedPlatforms.clear()
                            lastAutoPausedBySessionId = sessionId
                        }
                        lastAutoPausedPlatforms.add(targetPlatform)
                    }
                    if (sessionId != null && anonymousOrderId != null) {
                        repository.recordLifecycleEvent(
                            offerId = sessionId,
                            anonymousOrderId = anonymousOrderId,
                            eventType = "CROSS_APP_PAUSE",
                            details = "${targetPlatform.displayName}: ${result.outcome.name} (${result.message})"
                        )
                    }
                }
                val meaningfulMessages = results
                    .filter {
                        it.outcome != CrossAppPauseOutcome.NOT_INSTALLED &&
                            it.outcome != CrossAppPauseOutcome.NOT_ONLINE
                    }
                    .map { it.message }
                if (meaningfulMessages.isNotEmpty()) {
                    _statusEvent.value = meaningfulMessages.joinToString(" • ")
                }
                results
            } finally {
                isCrossAppSwitching = false
            }
        }
    }

    private fun maybeTriggerAutoResumeAfterCompletion(completedSessionId: String, completedPlatform: DeliveryPlatform) {
        val platformsToResume = synchronized(lastAutoPausedPlatforms) { lastAutoPausedPlatforms.toList() }
        if (platformsToResume.isEmpty()) return
        if (lastAutoPausedBySessionId != null && lastAutoPausedBySessionId != completedSessionId) return
        val access = hardwareAccess ?: return

        scope.launch {
            val currentSettings = settingsStore.settingsFlow.first()
            if (currentSettings.isPaused || !currentSettings.autoResumeOtherAppAfterDelivery) return@launch
            crossAppSwitchMutex.withLock {
                val activeList = synchronized(lastAutoPausedPlatforms) { lastAutoPausedPlatforms.toList() }
                if (activeList.isEmpty()) return@withLock
                isCrossAppSwitching = true
                try {
                    val bridge = buildCrossAppSwitchBridge(access)
                    val messages = mutableListOf<String>()
                    activeList.forEachIndexed { idx, pausedPlatform ->
                        val returnTo = if (idx == activeList.lastIndex) completedPlatform else null
                        val res = when (pausedPlatform) {
                            DeliveryPlatform.DOORDASH -> crossAppPauseCoordinator.resumeDoorDash(bridge, returnToPlatform = returnTo)
                            DeliveryPlatform.UBER_EATS, DeliveryPlatform.SHIPT -> null
                        }
                        if (res != null) messages += res.message
                    }
                    lastAutoPausedPlatforms.clear()
                    lastAutoPausedBySessionId = null
                    if (messages.isNotEmpty()) {
                        _statusEvent.value = messages.joinToString(" • ")
                    }
                } finally {
                    isCrossAppSwitching = false
                }
            }
        }
    }

    private fun buildAutomationBridge(
        access: LivePlatformHardwareAccess,
        adapter: com.example.dashwise.capture.PlatformAdapter
    ): PlatformActionBridge {
        return object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot {
                return access.readCurrentSnapshotForPlatform(adapter.platform)
            }

            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                if (!adapter.platform.supportsAutoTap) {
                    return false
                }
                return access.dispatchTap(control)
            }
        }
    }

    private suspend fun processIncomingLiveOffer(
        snapshot: CapturedScreenSnapshot,
        platform: DeliveryPlatform,
        currentSettings: DashWiseSettings
    ) {
        val adapter = platformRegistry.resolveByPlatform(platform)
        var workingSnapshot = snapshot
        val parseStart = System.currentTimeMillis()
        var parsed = adapter.parseOffer(workingSnapshot, offerParser)
        performanceMonitor.recordLatency(LatencyStage.PARSING, (System.currentTimeMillis() - parseStart).coerceAtLeast(1L))

        // OCR Fallback: Run on-device ML Kit OCR when accessibility text is missing payout/mileage
        // or when a shopping offer is missing its item count — strictly inside authorized platform foreground!
        val needsOcrFallback = !parsed.isEconomicsValid ||
            (parsed.isShopping && parsed.shoppingItemCount == 0)
        if (needsOcrFallback) {
            val now = System.currentTimeMillis()
            val access = hardwareAccess
            if (access != null && (now - lastOcrCaptureMs) >= ADAPTIVE_OCR_COOLDOWN_MS) {
                lastOcrCaptureMs = now
                val enriched = enrichSnapshotWithAuthorizedOcr(workingSnapshot, access)
                if (enriched != null) {
                    workingSnapshot = enriched
                    parsed = offerParser.parse(
                        rawText = workingSnapshot.screenText,
                        platformHint = platform,
                        explicitAddOnHint = adapter.isAddOnScreen(workingSnapshot)
                    )
                }
            }
        }

        if (platform == DeliveryPlatform.DOORDASH) {
            com.example.dashwise.capture.DoorDashAdapter.extractThisDashTotal(workingSnapshot.screenText)?.let { dashTotal ->
                lastObservedDoorDashTotal = dashTotal
            }
        }

        val now = snapshot.capturedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        var activeSession = repository.getActiveDeliverySession()
        if (parsed.isAddOn && activeSession == null) {
            activeSession = promoteRecentOpenOfferToActiveDelivery(platform, now, maxAgeMs = 60 * 60_000L)
        }

        // Never re-capture the currently active delivery on the same platform as a brand new offer
        if (!parsed.isAddOn &&
            activeSession != null &&
            activeSession.platform == platform &&
            parsed.offeredPayout != null &&
            kotlin.math.abs(activeSession.offeredPayout - parsed.offeredPayout) <= 0.01 &&
            (parsed.merchantName == "Unknown Merchant" ||
                activeSession.merchantName.contains(parsed.merchantName, ignoreCase = true) ||
                parsed.merchantName.contains(activeSession.merchantName, ignoreCase = true))
        ) {
            return
        }

        // Only treat an offer as an add-on when the offer itself carries real add-on evidence
        // (e.g. "Add to your route", "+$X.XX" + "+X.X mi"), OR when a single-stop OCR frame is
        // missing economics (NEEDS_REVIEW) and might be a clipped add-on awaiting pickup corroboration.
        // Any complete standalone offer arriving while a previous session is lingering (e.g. after
        // canceling a Chili's stack) MUST be treated as a brand-new offer — NEVER merged as an add-on!
        val isPossiblePartialAddOn = !parsed.isEconomicsValid && !parsed.isStacked && parsed.dropoffCount <= 1
        val isAddOnContext = activeSession != null &&
            activeSession.platform == platform &&
            currentSettings.addOnRecognition &&
            (parsed.isAddOn || isPossiblePartialAddOn)
        val effectiveIsAddOn = isAddOnContext || parsed.isAddOn

        // If an add-on card is captured while the active delivery's store name is still visible in the
        // background window (e.g. IHOP behind a new Wawa add-on), prefer the NEW store name rather than
        // duplicating the active session's merchant!
        if (isAddOnContext && activeSession != null && parsed.stopMerchants.size >= 2) {
            val activeStores = activeSession.merchantName.split(" + ").map { it.trim().lowercase(Locale.US) }
            val distinctNewStore = parsed.stopMerchants.firstOrNull { cand ->
                val cl = cand.trim().lowercase(Locale.US)
                !OfferParser.isUiChromeLabel(cand) &&
                    !OfferParser.isCustomerOrMenuItemLabel(cand) &&
                    activeStores.none { activeStore ->
                        activeStore == cl || activeStore.contains(cl) || cl.contains(activeStore)
                    }
            }
            if (distinctNewStore != null && !distinctNewStore.equals(parsed.merchantName, ignoreCase = true)) {
                val slug = distinctNewStore.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "unknown" }
                parsed = parsed.copy(
                    merchantName = distinctNewStore,
                    merchantLocationId = "${platform.name.lowercase(Locale.US)}_$slug",
                    stopMerchants = listOf(distinctNewStore)
                )
            }
        }

        // Fast-path: identical offer already displayed in overlay with up-to-date economics & item count
        val currentOverlay = _liveOverlay.value
        if (currentOverlay != null &&
            parsed.fingerprint == currentOverlay.offer.fingerprint &&
            !(currentOverlay.isCheckingHold && parsed.isEconomicsValid) &&
            !(parsed.isShopping && parsed.shoppingItemCount > currentOverlay.offer.shoppingItemCount)
        ) {
            return
        }

        // Strict + fuzzy DB-level duplicate protection (independent of overlay visibility!)
        val dedupWindowMs = if (platform == DeliveryPlatform.SHIPT) {
            SHIPT_DUPLICATE_OFFER_WINDOW_MS
        } else {
            STANDARD_DUPLICATE_OFFER_WINDOW_MS
        }
        val existingDup = repository.findRecentMatchingOffer(
            platform = platform,
            fingerprint = parsed.fingerprint,
            merchantName = parsed.merchantName,
            offeredPayout = parsed.offeredPayout,
            listedMileage = parsed.listedMileage,
            dropoffCount = parsed.dropoffCount,
            isAddOn = effectiveIsAddOn,
            windowMs = dedupWindowMs,
            now = now
        ) ?: currentOverlay?.offer?.takeIf { open ->
            val bothHaveMiles = open.listedMileage > 0.0 && parsed.listedMileage != null && parsed.listedMileage > 0.0
            val milesCompatible = !bothHaveMiles || kotlin.math.abs(open.listedMileage - parsed.listedMileage!!) <= 0.15
            val shiptPayoutCompatible = platform != DeliveryPlatform.SHIPT ||
                (parsed.offeredPayout != null && kotlin.math.abs(open.offeredPayout - parsed.offeredPayout) <= 0.05)
            open.platform == platform &&
                open.isAddOn == effectiveIsAddOn &&
                (now - open.createdAt) <= 30_000L &&
                milesCompatible &&
                shiptPayoutCompatible &&
                open.status in setOf(OfferStatus.OFFER_RECEIVED, OfferStatus.OFFER_VERIFIED, OfferStatus.NEEDS_REVIEW) &&
                (open.status == OfferStatus.NEEDS_REVIEW ||
                    (open.merchantName != "Unknown Merchant" &&
                        parsed.merchantName != "Unknown Merchant" &&
                        (open.merchantName.equals(parsed.merchantName, ignoreCase = true) ||
                            open.merchantName.contains(parsed.merchantName, ignoreCase = true) ||
                            parsed.merchantName.contains(open.merchantName, ignoreCase = true))))
        }

        val profile = repository.getSelectedProfileOrDefault()
        val observations = repository.getAllMerchantObservations()
        val (daiDelta, _) = daiEngine.computeAdaptiveDurationDeltaMinutes(parsed.merchantLocationId, observations, now)
        val canApplyDai = currentSettings.daiAdaptiveRatingEnabled &&
            observations.size >= AdaptiveIntelligenceEngine.MIN_TOTAL_OBSERVATIONS_FOR_ADAPTIVE_MODE

        if (existingDup != null) {
            val improvedMerchant = existingDup.merchantName == "Unknown Merchant" && parsed.merchantName != "Unknown Merchant"
            val improvedItems = parsed.shoppingItemCount > existingDup.shoppingItemCount
            val improvedEconomics = (existingDup.status == OfferStatus.NEEDS_REVIEW && parsed.isEconomicsValid) ||
                (existingDup.listedMileage <= 0.0 && parsed.listedMileage != null && parsed.listedMileage > 0.0)
            val correctedPayout = parsed.offeredPayout != null &&
                parsed.offeredPayout > 0.0 &&
                kotlin.math.abs(existingDup.offeredPayout - parsed.offeredPayout) > 0.01 &&
                (existingDup.status == OfferStatus.NEEDS_REVIEW || (now - existingDup.createdAt) <= 30_000L)
            val correctedStack = parsed.dropoffCount != existingDup.dropoffCount &&
                (now - existingDup.createdAt) <= 30_000L &&
                existingDup.status in setOf(OfferStatus.OFFER_RECEIVED, OfferStatus.OFFER_VERIFIED, OfferStatus.NEEDS_REVIEW)
            val canUpgradeInPlace = !existingDup.status.isCompletedOrReconciled() &&
                (improvedMerchant || improvedItems || improvedEconomics || correctedPayout || correctedStack)

            if (canUpgradeInPlace) {
                val upgradedPayout = parsed.offeredPayout?.takeIf { it > 0.0 } ?: existingDup.offeredPayout
                val upgradedMiles = parsed.listedMileage?.takeIf { it > 0.0 } ?: existingDup.listedMileage
                val upgradedItems = maxOf(existingDup.shoppingItemCount, parsed.shoppingItemCount)
                val upgradedUnits = maxOf(existingDup.shoppingUnitCount, parsed.shoppingUnitCount)
                val upgradedMerchant = if (improvedMerchant) parsed.merchantName else existingDup.merchantName
                val upgradedDropoffs = if (correctedStack) parsed.dropoffCount else existingDup.dropoffCount
                val upgradedPickups = if (correctedStack) parsed.pickupCount else existingDup.pickupCount
                val upgradedIsStacked = !existingDup.isAddOn && (upgradedDropoffs > 1 || upgradedPickups > 1)
                val upgradedRating = if (upgradedPayout > 0.0 && upgradedMiles > 0.0) {
                    ratingEngine.evaluate(
                        input = SmartRatingInput(
                            offeredPayout = upgradedPayout,
                            listedMileage = upgradedMiles,
                            estimatedMinutes = parsed.estimatedMinutes,
                            pickupCount = upgradedPickups,
                            dropoffCount = upgradedDropoffs,
                            isShopping = existingDup.isShopping || parsed.isShopping,
                            shoppingItemCount = upgradedItems,
                            shoppingUnitCount = upgradedUnits,
                            isAddOn = existingDup.isAddOn,
                            isHeavyItem = existingDup.isHeavyItem || parsed.isHeavyItem,
                            platformDurationIncludesShopping = parsed.hasExplicitDuration,
                            daiAdjustedMinutesDelta = daiDelta
                        ),
                        profile = profile,
                        applyAdaptiveDelta = canApplyDai
                    )
                } else {
                    null
                }
                val upgradedOffer = existingDup.copy(
                    fingerprint = parsed.fingerprint,
                    merchantName = upgradedMerchant,
                    merchantLocationId = if (improvedMerchant) parsed.merchantLocationId else existingDup.merchantLocationId,
                    offeredPayout = upgradedPayout,
                    listedMileage = upgradedMiles,
                    estimatedMinutes = if (improvedItems || improvedEconomics || correctedPayout) parsed.estimatedMinutes else existingDup.estimatedMinutes,
                    pickupCount = upgradedPickups,
                    dropoffCount = upgradedDropoffs,
                    isStacked = upgradedIsStacked,
                    shoppingItemCount = upgradedItems,
                    shoppingUnitCount = upgradedUnits,
                    smartRating = upgradedRating?.score ?: existingDup.smartRating,
                    ratingCategory = upgradedRating?.category ?: existingDup.ratingCategory,
                    dollarsPerMile = upgradedRating?.dollarsPerMile ?: existingDup.dollarsPerMile,
                    estimatedHourly = upgradedRating?.estimatedHourly ?: existingDup.estimatedHourly,
                    estimatedExpense = upgradedRating?.estimatedExpense ?: existingDup.estimatedExpense,
                    estimatedProfit = upgradedRating?.estimatedProfit ?: existingDup.estimatedProfit,
                    status = if ((improvedEconomics || correctedPayout) && upgradedRating != null && !upgradedRating.isRatingWithheld) {
                        OfferStatus.OFFER_VERIFIED
                    } else {
                        existingDup.status
                    }
                )
                if (upgradedOffer.platform != DeliveryPlatform.SHIPT || repository.getOfferById(upgradedOffer.id) != null) {
                    repository.updateOffer(upgradedOffer)
                } else {
                    pendingShiptPreviewOffer = upgradedOffer
                    pendingShiptPreviewAtMs = now
                }

                val isStillActionable = upgradedOffer.status in setOf(
                    OfferStatus.OFFER_RECEIVED,
                    OfferStatus.OFFER_VERIFIED,
                    OfferStatus.NEEDS_REVIEW
                )
                val automationInFlight = activeAutomationJob?.isActive == true
                if (isStillActionable && !automationInFlight && upgradedRating != null && !upgradedRating.isRatingWithheld) {
                    val upgradedAddOnEval = if (isAddOnContext && activeSession != null) {
                        addonManager.evaluateIncrementalAddOn(
                            activeParent = activeSession,
                            parsedAddOn = parsed.copy(
                                offeredPayout = upgradedPayout,
                                listedMileage = upgradedMiles,
                                dropoffCount = upgradedDropoffs
                            ),
                            profile = profile,
                            applyAdaptiveDelta = canApplyDai,
                            daiDeltaMinutes = daiDelta
                        )
                    } else {
                        null
                    }
                    val ruleEval = ruleEvaluator.evaluate(
                        parsed = parsed,
                        rating = upgradedRating,
                        profile = profile,
                        effectiveMode = currentSettings.effectiveAutomationMode,
                        isReliablyLinkedAddOn = isAddOnContext,
                        blockedMerchants = currentSettings.blockedMerchants,
                        projectedCombinedRating = upgradedAddOnEval?.combinedRating
                    )
                    val adapterForAuto = platformRegistry.resolveByPlatform(upgradedOffer.platform)
                    val shouldRunAuto = (improvedEconomics || improvedItems || correctedPayout) && (
                        (ruleEval.recommendedAction == AutomationDecisionAction.AUTO_ACCEPT && adapterForAuto.supportsAutoAccept) ||
                            (ruleEval.recommendedAction == AutomationDecisionAction.AUTO_DECLINE && adapterForAuto.supportsAutoDecline)
                        )
                    val upgradedSummary = upgradedAddOnEval?.let { addOnEval ->
                        String.format(
                            Locale.US,
                            "Combined: $%.2f • %.1f mi • %d stops",
                            addOnEval.projectedCombinedPayout,
                            addOnEval.projectedCombinedMileage,
                            addOnEval.projectedCombinedDropoffs
                        )
                    }
                    val refreshedOverlay = LiveOfferOverlayState(
                        offer = upgradedOffer,
                        parsed = parsed,
                        rating = upgradedRating,
                        ruleEvaluation = ruleEval,
                        isCheckingHold = false,
                        holdReason = null,
                        isPendingAutomation = shouldRunAuto,
                        pendingAction = ruleEval.recommendedAction,
                        projectedCombinedSummary = upgradedSummary
                    )
                    _liveOverlay.value = refreshedOverlay
                    floatingOverlay.showOrUpdate(
                        state = refreshedOverlay,
                        onAccept = { dispatchManualOverlayAction(refreshedOverlay, accept = true) },
                        onDecline = { dispatchManualOverlayAction(refreshedOverlay, accept = false) },
                        onCancelAutomation = { cancelPendingAutomation() },
                        onDismiss = { dismissOverlayWithCooldown(upgradedOffer.fingerprint) }
                    )
                    if (shouldRunAuto) {
                        runLiveAutomationDecision(refreshedOverlay, currentSettings)
                    }
                }
            } else {
                // Already captured — never insert a duplicate or re-trigger automation/audio!
                val isStillOpen = existingDup.status in setOf(OfferStatus.OFFER_RECEIVED, OfferStatus.OFFER_VERIFIED)
                val recentlyDismissed = (existingDup.fingerprint == lastDismissedFingerprint || parsed.fingerprint == lastDismissedFingerprint) &&
                    (now - lastDismissedAtMs) < OVERLAY_DISMISS_COOLDOWN_MS
                if (isStillOpen && _liveOverlay.value == null && activeAutomationJob?.isActive != true && !recentlyDismissed && existingDup.offeredPayout > 0.0 && existingDup.listedMileage > 0.0) {
                    val existingRating = ratingEngine.evaluate(
                        input = SmartRatingInput(
                            offeredPayout = existingDup.offeredPayout,
                            listedMileage = existingDup.listedMileage,
                            estimatedMinutes = existingDup.estimatedMinutes,
                            pickupCount = existingDup.pickupCount,
                            dropoffCount = existingDup.dropoffCount,
                            isShopping = existingDup.isShopping,
                            shoppingItemCount = existingDup.shoppingItemCount,
                            shoppingUnitCount = existingDup.shoppingUnitCount,
                            isAddOn = existingDup.isAddOn,
                            daiAdjustedMinutesDelta = daiDelta
                        ),
                        profile = profile,
                        applyAdaptiveDelta = canApplyDai
                    )
                    val existingRuleEval = ruleEvaluator.evaluate(
                        parsed = parsed,
                        rating = existingRating,
                        profile = profile,
                        effectiveMode = currentSettings.effectiveAutomationMode,
                        blockedMerchants = currentSettings.blockedMerchants
                    )
                    val restoredOverlay = LiveOfferOverlayState(
                        offer = existingDup,
                        parsed = parsed,
                        rating = existingRating,
                        ruleEvaluation = existingRuleEval,
                        isCheckingHold = false,
                        holdReason = null,
                        isPendingAutomation = false,
                        pendingAction = existingRuleEval.recommendedAction,
                        projectedCombinedSummary = null
                    )
                    _liveOverlay.value = restoredOverlay
                    floatingOverlay.showOrUpdate(
                        state = restoredOverlay,
                        onAccept = { dispatchManualOverlayAction(restoredOverlay, accept = true) },
                        onDecline = { dispatchManualOverlayAction(restoredOverlay, accept = false) },
                        onCancelAutomation = { cancelPendingAutomation() },
                        onDismiss = { dismissOverlayWithCooldown(existingDup.fingerprint) }
                    )
                }
            }
            lastProcessedOfferFingerprint = parsed.fingerprint
            return
        }

        // Extra in-memory guardrail: never re-register an identical offer fingerprint within the active dedup window
        val regKey = "${platform.name}|${parsed.fingerprint}"
        val lastRegAt = recentlyRegisteredOfferKeys[regKey]
        if (lastRegAt != null && (now - lastRegAt) in 0L..dedupWindowMs) {
            return
        }

        // Never persist bogus $0.00 ghost cards (e.g., partial/active delivery frames missing payout)
        if (parsed.offeredPayout == null || parsed.offeredPayout <= 0.0) {
            performanceMonitor.increment(DiagnosticCounter.UNVERIFIED_SIGNAL)
            OfferPipelineLogger.shared.logFailure(
                stage = OfferPipelineStage.PARSING,
                reason = "Missing payout (${parsed.payoutHoldReason ?: parsed.missingFields.joinToString(",")})",
                platform = platform,
                offerRef = parsed.fingerprint.take(10),
                rawSnippet = workingSnapshot.screenText
            )
            return
        }

        // Different offer appeared -> cancel any stale automation immediately
        _liveOverlay.value?.let { old ->
            if (old.offer.fingerprint != parsed.fingerprint) {
                automationMachine.cancelPendingDecision(old.offer.id)
                activeAutomationJob?.cancel()
            }
        }

        lastProcessedOfferFingerprint = parsed.fingerprint
        performanceMonitor.increment(DiagnosticCounter.UNIQUE_SIGNAL)
        if (parsed.recoveredOcrDecimal) performanceMonitor.increment(DiagnosticCounter.RECOVERED_OCR)
        if (parsed.missingFields.isNotEmpty()) performanceMonitor.increment(DiagnosticCounter.MISSING_FIELD, parsed.missingFields.size)
        if (parsed.payoutHoldReason != null) performanceMonitor.increment(DiagnosticCounter.PAYOUT_HOLD)
        if (parsed.mileageHoldReason != null) performanceMonitor.increment(DiagnosticCounter.MILEAGE_HOLD)

        var projectedCombinedSummary: String? = null
        var projectedCombinedRating: com.example.dashwise.rating.SmartRatingResult? = null

        val rating = if (parsed.isEconomicsValid) {
            if (isAddOnContext) {
                val addOnEval = addonManager.evaluateIncrementalAddOn(
                    activeParent = activeSession!!,
                    parsedAddOn = parsed,
                    profile = profile,
                    applyAdaptiveDelta = canApplyDai,
                    daiDeltaMinutes = daiDelta
                )
                projectedCombinedRating = addOnEval.combinedRating
                projectedCombinedSummary = String.format(
                    Locale.US,
                    "Combined: $%.2f • %.1f mi • %d stops",
                    addOnEval.projectedCombinedPayout,
                    addOnEval.projectedCombinedMileage,
                    addOnEval.projectedCombinedDropoffs
                )
                addOnEval.incrementalRating
            } else {
                    ratingEngine.evaluate(
                        input = SmartRatingInput(
                            offeredPayout = parsed.offeredPayout!!,
                            listedMileage = parsed.listedMileage!!,
                            estimatedMinutes = parsed.estimatedMinutes,
                            pickupCount = parsed.pickupCount,
                            dropoffCount = parsed.dropoffCount,
                            isShopping = parsed.isShopping,
                            shoppingItemCount = parsed.shoppingItemCount,
                            shoppingUnitCount = parsed.shoppingUnitCount,
                            isAddOn = parsed.isAddOn,
                            isHeavyItem = parsed.isHeavyItem,
                            platformDurationIncludesShopping = parsed.hasExplicitDuration,
                            daiAdjustedMinutesDelta = daiDelta
                        ),
                        profile = profile,
                        applyAdaptiveDelta = canApplyDai
                    )
                }
            } else {
                SmartRatingResult(
                    score = 0,
                    category = RatingCategory.REJECT,
                    dollarsPerMile = 0.0,
                    estimatedHourly = 0.0,
                    effectiveMileage = parsed.listedMileage ?: 0.0,
                    effectiveMinutes = parsed.estimatedMinutes.toDouble(),
                    estimatedExpense = 0.0,
                    estimatedProfit = 0.0,
                    isRatingWithheld = true,
                    withheldReason = parsed.payoutHoldReason ?: parsed.mileageHoldReason ?: "Offer economics unverified"
                )
            }

        val ruleEval = ruleEvaluator.evaluate(
            parsed = parsed,
            rating = rating,
            profile = profile,
            effectiveMode = currentSettings.effectiveAutomationMode,
            isReliablyLinkedAddOn = isAddOnContext,
            blockedMerchants = currentSettings.blockedMerchants,
            projectedCombinedRating = projectedCombinedRating
        )
        if (rating.isRatingWithheld) {
            OfferPipelineLogger.shared.logFailure(
                stage = OfferPipelineStage.PARSING,
                reason = "Rating withheld: ${rating.withheldReason ?: "unverified economics"}",
                platform = platform,
                offerRef = parsed.fingerprint.take(10),
                rawSnippet = workingSnapshot.screenText
            )
        } else {
            OfferPipelineLogger.shared.logStage(
                stage = OfferPipelineStage.RULES,
                outcome = ruleEval.recommendedAction.name,
                platform = platform,
                offerRef = parsed.fingerprint.take(10),
                reason = "score=${rating.score} payout=$${"%.2f".format(Locale.US, parsed.offeredPayout ?: 0.0)} mi=${parsed.listedMileage ?: 0.0} mode=${currentSettings.effectiveAutomationMode.name}"
            )
        }

        val commitStart = System.currentTimeMillis()
        val offerId = "offer_${UUID.randomUUID().toString().take(10)}"
        val anonId = "ORD-${offerId.takeLast(4).uppercase()}"
        val storedMerchantName = if (parsed.isStacked && !effectiveIsAddOn && parsed.stopMerchants.size >= 2) {
            parsed.stopMerchants
                .filter { !OfferParser.isUiChromeLabel(it) && !OfferParser.isCustomerOrMenuItemLabel(it) }
                .distinctBy { it.lowercase(Locale.US) }
                .take(3)
                .joinToString(" + ")
                .ifBlank { parsed.merchantName }
        } else {
            parsed.merchantName
        }
        val offerEntity = OfferEntity(
            id = offerId,
            anonymousOrderId = anonId,
            fingerprint = parsed.fingerprint,
            platform = platform,
            merchantName = storedMerchantName,
            merchantLocationId = parsed.merchantLocationId,
            offeredPayout = parsed.offeredPayout ?: 0.0,
            listedMileage = parsed.listedMileage ?: 0.0,
            estimatedMinutes = parsed.estimatedMinutes,
            pickupCount = parsed.pickupCount,
            dropoffCount = parsed.dropoffCount,
            isShopping = parsed.isShopping,
            shoppingItemCount = parsed.shoppingItemCount,
            shoppingUnitCount = parsed.shoppingUnitCount,
            isStacked = parsed.isStacked,
            isAddOn = isAddOnContext || parsed.isAddOn,
            isMixedStack = parsed.isMixedStack,
            smartRating = rating.score,
            ratingCategory = rating.category,
            dollarsPerMile = rating.dollarsPerMile,
            estimatedHourly = rating.estimatedHourly,
            estimatedExpense = rating.estimatedExpense,
            estimatedProfit = rating.estimatedProfit,
            status = if (parsed.isEconomicsValid && !rating.isRatingWithheld) OfferStatus.OFFER_VERIFIED else OfferStatus.NEEDS_REVIEW,
            workflowType = parsed.workflowType,
            requirementsCsv = parsed.requirements.joinToString(",") { it.name },
            potentialAdditionalTip = parsed.potentialAdditionalTip,
            isHeavyItem = parsed.isHeavyItem,
            isSimulated = false,
            createdAt = now
        )
        // Shipt is preview-only until the driver actually claims the order:
        // show the Smart Rating overlay without inserting into the database/history.
        if (platform == DeliveryPlatform.SHIPT) {
            val isSamePreview = pendingShiptPreviewOffer?.let { prev ->
                prev.fingerprint == offerEntity.fingerprint || (
                    kotlin.math.abs(prev.offeredPayout - offerEntity.offeredPayout) <= 0.01 &&
                        kotlin.math.abs(prev.listedMileage - offerEntity.listedMileage) <= 0.25
                    )
            } == true
            val upgradedPreview = if (isSamePreview) {
                val prev = pendingShiptPreviewOffer!!
                val bestMerchant = if (prev.merchantName == "Unknown Merchant" && offerEntity.merchantName != "Unknown Merchant") {
                    offerEntity.merchantName
                } else {
                    prev.merchantName
                }
                offerEntity.copy(
                    id = prev.id,
                    anonymousOrderId = prev.anonymousOrderId,
                    merchantName = bestMerchant,
                    shoppingItemCount = maxOf(prev.shoppingItemCount, offerEntity.shoppingItemCount),
                    shoppingUnitCount = maxOf(prev.shoppingUnitCount, offerEntity.shoppingUnitCount)
                )
            } else {
                offerEntity
            }
            pendingShiptPreviewOffer = upgradedPreview
            pendingShiptPreviewAtMs = now

            val isReadyForPreview = parsed.isEconomicsValid && !rating.isRatingWithheld
            val recentlyDismissedPreview = (upgradedPreview.fingerprint == lastDismissedFingerprint || parsed.fingerprint == lastDismissedFingerprint) &&
                (now - lastDismissedAtMs) < OVERLAY_DISMISS_COOLDOWN_MS
            if (!recentlyDismissedPreview) {
                val previewOverlay = LiveOfferOverlayState(
                    offer = upgradedPreview,
                    parsed = parsed,
                    rating = rating,
                    ruleEvaluation = ruleEval,
                    isCheckingHold = !isReadyForPreview,
                    holdReason = parsed.payoutHoldReason ?: parsed.mileageHoldReason ?: rating.withheldReason,
                    isPendingAutomation = false,
                    pendingAction = AutomationDecisionAction.NONE,
                    projectedCombinedSummary = null
                )
                _liveOverlay.value = previewOverlay
                floatingOverlay.showOrUpdate(
                    state = previewOverlay,
                    onAccept = { dispatchManualOverlayAction(previewOverlay, accept = true) },
                    onDecline = { dispatchManualOverlayAction(previewOverlay, accept = false) },
                    onCancelAutomation = { cancelPendingAutomation() },
                    onDismiss = { dismissOverlayWithCooldown(upgradedPreview.fingerprint) }
                )
                performanceMonitor.increment(DiagnosticCounter.OVERLAY_SHOWN)
                if (parsed.isEconomicsValid && !isSamePreview) {
                    soundManager.playForOffer(parsed.fingerprint, rating.score, currentSettings)
                }
            }
            return
        }

        recentlyRegisteredOfferKeys[regKey] = now
        repository.upsertOffer(offerEntity)
        repository.recordLifecycleEvent(offerId, anonId, "NEW", "Live offer captured (${platform.displayName})", now)

        val isReadyForAction = parsed.isEconomicsValid && !rating.isRatingWithheld
        if (isReadyForAction) {
            performanceMonitor.increment(DiagnosticCounter.RECOGNIZED_OFFER)
            if (isAddOnContext) performanceMonitor.increment(DiagnosticCounter.ADDON_CAPTURE_SUCCESS)
            repository.recordLifecycleEvent(offerId, anonId, "VERIFIED", "Smart Rating ${rating.score}", now + 1)
        } else {
            performanceMonitor.increment(DiagnosticCounter.UNVERIFIED_SIGNAL)
        }

        val overlayState = LiveOfferOverlayState(
            offer = offerEntity,
            parsed = parsed,
            rating = rating,
            ruleEvaluation = ruleEval,
            isCheckingHold = !isReadyForAction,
            holdReason = parsed.payoutHoldReason ?: parsed.mileageHoldReason ?: rating.withheldReason,
            isPendingAutomation = isReadyForAction && (
                (ruleEval.recommendedAction == AutomationDecisionAction.AUTO_ACCEPT && adapter.supportsAutoAccept) ||
                    (ruleEval.recommendedAction == AutomationDecisionAction.AUTO_DECLINE && adapter.supportsAutoDecline)
                ),
            pendingAction = ruleEval.recommendedAction,
            projectedCombinedSummary = projectedCombinedSummary
        )

        _liveOverlay.value = overlayState
        floatingOverlay.showOrUpdate(
            state = overlayState,
            onAccept = { dispatchManualOverlayAction(overlayState, accept = true) },
            onDecline = { dispatchManualOverlayAction(overlayState, accept = false) },
            onCancelAutomation = { cancelPendingAutomation() },
            onDismiss = { dismissOverlayWithCooldown(offerEntity.fingerprint) }
        )
        performanceMonitor.increment(DiagnosticCounter.OVERLAY_SHOWN)
        repository.recordLifecycleEvent(offerId, anonId, "OVERLAY", "Live floating overlay displayed", now + 2)
        performanceMonitor.recordLatency(LatencyStage.COMMIT, (System.currentTimeMillis() - commitStart).coerceAtLeast(1L))

        if (parsed.isEconomicsValid && !overlayState.isPendingAutomation) {
            soundManager.playForOffer(parsed.fingerprint, rating.score, currentSettings)
        }

        if (overlayState.isPendingAutomation) {
            runLiveAutomationDecision(overlayState, currentSettings)
        }
    }

    private fun dismissOverlayWithCooldown(fingerprint: String) {
        lastDismissedFingerprint = fingerprint
        lastDismissedAtMs = System.currentTimeMillis()
        hideAllOverlays()
    }

    private fun runLiveAutomationDecision(
        overlay: LiveOfferOverlayState,
        currentSettings: DashWiseSettings
    ) {
        val access = hardwareAccess ?: return
        activeAutomationJob?.cancel()
        activeAutomationJob = scope.launch {
            performanceMonitor.increment(DiagnosticCounter.AUTOMATION_REQUEST)
            val adapter = platformRegistry.resolveByPlatform(overlay.offer.platform)
            val bridge = buildAutomationBridge(access, adapter)

            val result: AutomationExecutionResult = automationMachine.executeDecision(
                offerId = overlay.offer.id,
                expectedFingerprint = overlay.offer.fingerprint,
                action = overlay.pendingAction,
                adapter = adapter,
                bridge = bridge,
                requireDeclineConfirmation = currentSettings.autoDeclineConfirmation,
                requireAcceptanceVerification = currentSettings.autoAcceptanceVerification,
                offerMerchantHint = overlay.offer.merchantName,
                offerPayoutHint = overlay.offer.offeredPayout,
                onBeforeTapDispatch = {
                    // Play distinctive audio feedback right as automated action commits (after cancel window)
                    when (overlay.pendingAction) {
                        AutomationDecisionAction.AUTO_ACCEPT ->
                            soundManager.playAutoAcceptCashRegister(overlay.offer.id, currentSettings)
                        AutomationDecisionAction.AUTO_DECLINE ->
                            soundManager.playAutoDeclineFailure(overlay.offer.id, currentSettings)
                        AutomationDecisionAction.NONE,
                        AutomationDecisionAction.HOLD_FOR_VERIFICATION -> Unit
                    }
                    // Synchronously detach floating overlay before tapping so top-right Decline / X buttons are 100% unobstructed
                    floatingOverlay.hideAndWait()
                    kotlinx.coroutines.delay(120L)
                },
                extractFingerprint = { snap ->
                    resolveLiveFingerprintForOverlay(snap, adapter, overlay)
                }
            )
            handleAutomationOutcome(overlay, result, requestedAction = overlay.pendingAction)
        }
    }

    /**
     * Resolves the live screen's offer fingerprint for pre-tap identity verification.
     * Prevents false-positive STALE_ABORT retries when the exact same offer's merchant text
     * finishes rendering (e.g. "Sonic Drive-In" -> "Sonic Drive-In (5625)" or a transient map label
     * disappears), while still strictly aborting if payout, mileage, dropoffs, or merchant changed
     * to a different offer.
     */
    private fun resolveLiveFingerprintForOverlay(
        snap: CapturedScreenSnapshot,
        adapter: com.example.dashwise.capture.PlatformAdapter,
        overlay: LiveOfferOverlayState
    ): String? {
        if (!adapter.isOfferScreen(snap)) return null
        val parsedNow = adapter.parseOffer(snap, offerParser)
        if (parsedNow.fingerprint == overlay.offer.fingerprint) {
            return overlay.offer.fingerprint
        }
        val expected = overlay.offer
        val payoutMatches = parsedNow.offeredPayout != null &&
            kotlin.math.abs(parsedNow.offeredPayout - expected.offeredPayout) <= 0.01
        val mileageMatches = parsedNow.listedMileage != null &&
            kotlin.math.abs(parsedNow.listedMileage - expected.listedMileage) <= 0.1
        val dropoffsMatch = parsedNow.dropoffCount == expected.dropoffCount
        if (payoutMatches && mileageMatches && dropoffsMatch) {
            val m1 = expected.merchantName.trim().lowercase(Locale.US)
            val m2 = parsedNow.merchantName.trim().lowercase(Locale.US)
            val sameOrRefinedMerchant = m1 == m2 ||
                (m1.length >= 4 && m2.startsWith(m1)) ||
                (m2.length >= 4 && m1.startsWith(m2)) ||
                OfferParser.isUiChromeLabel(expected.merchantName) ||
                OfferParser.isUiChromeLabel(parsedNow.merchantName)
            if (sameOrRefinedMerchant) {
                return expected.fingerprint
            }
        }
        return parsedNow.fingerprint
    }

    fun dispatchManualOverlayAction(overlay: LiveOfferOverlayState, accept: Boolean) {
        automationMachine.cancelPendingDecision(overlay.offer.id)
        activeAutomationJob?.cancel()
        activeAutomationJob = scope.launch {
            val access = hardwareAccess
            val currentSettings = settingsStore.settingsFlow.first()
            val adapter = platformRegistry.resolveByPlatform(overlay.offer.platform)
            // Rating-only platforms (e.g. Shipt) never receive automated accept/decline taps
            if (!overlay.offer.isSimulated && !adapter.supportsAutoAccept && !adapter.supportsAutoDecline) {
                dismissOverlayWithCooldown(overlay.offer.fingerprint)
                return@launch
            }
            if (!accept && !adapter.supportsAutoDecline) {
                dismissOverlayWithCooldown(overlay.offer.fingerprint)
                return@launch
            }
            if (access != null && !overlay.offer.isSimulated) {
                val bridge = buildAutomationBridge(access, adapter)
                val immediateMachine = AutomationStateMachine(
                    cancellationIntervalMs = 0L,
                    declineVerificationIntervalMs = 1_600L
                )
                val requestedAction = if (accept) AutomationDecisionAction.AUTO_ACCEPT else AutomationDecisionAction.AUTO_DECLINE
                val res = immediateMachine.executeDecision(
                    offerId = overlay.offer.id,
                    expectedFingerprint = overlay.offer.fingerprint,
                    action = requestedAction,
                    adapter = adapter,
                    bridge = bridge,
                    requireDeclineConfirmation = currentSettings.autoDeclineConfirmation,
                    requireAcceptanceVerification = currentSettings.autoAcceptanceVerification,
                    offerMerchantHint = overlay.offer.merchantName,
                    offerPayoutHint = overlay.offer.offeredPayout,
                    onBeforeTapDispatch = {
                        floatingOverlay.hideAndWait()
                        kotlinx.coroutines.delay(120L)
                    },
                    extractFingerprint = { snap ->
                        resolveLiveFingerprintForOverlay(snap, adapter, overlay)
                    }
                )
                handleAutomationOutcome(overlay, res, requestedAction = requestedAction)
            } else {
                val now = System.currentTimeMillis()
                if (accept) {
                    commitAcceptedOffer(overlay, now, now, now, logOutcomeEvent = true)
                } else {
                    commitDeclinedOffer(overlay, now, now, null, now, logOutcomeEvent = true)
                }
            }
        }
    }

    fun cancelPendingAutomation() {
        val current = _liveOverlay.value ?: return
        automationMachine.cancelPendingDecision(current.offer.id)
        activeAutomationJob?.cancel()
        val updated = current.copy(isPendingAutomation = false)
        _liveOverlay.value = updated
        floatingOverlay.showOrUpdate(
            state = updated,
            onAccept = { dispatchManualOverlayAction(updated, accept = true) },
            onDecline = { dispatchManualOverlayAction(updated, accept = false) },
            onCancelAutomation = { cancelPendingAutomation() },
            onDismiss = { hideAllOverlays() }
        )
    }

    internal suspend fun handleAutomationOutcome(
        overlay: LiveOfferOverlayState,
        result: AutomationExecutionResult,
        requestedAction: AutomationDecisionAction = overlay.pendingAction
    ) {
        val baseEventTs = maxOf(
            result.decisionRequestedAt,
            overlay.offer.createdAt + 10L
        )
        result.timelineEvents.forEachIndexed { idx, (type, details) ->
            repository.recordLifecycleEvent(
                offerId = overlay.offer.id,
                anonymousOrderId = overlay.offer.anonymousOrderId,
                eventType = type,
                details = details,
                timestamp = baseEventTs + idx
            )
        }
        if (result.dispatchCount > 0) {
            performanceMonitor.increment(DiagnosticCounter.NATIVE_DISPATCH, result.dispatchCount)
        }

        val hasLoggedAccepted = result.timelineEvents.any { it.first == "ACCEPTED" }
        val hasLoggedDeclined = result.timelineEvents.any { it.first == "DECLINED" }
        val latestSettings = settingsStore.settingsFlow.first()
        when (result.finalState) {
            AutomationState.VERIFIED_ACCEPTED -> {
                performanceMonitor.increment(DiagnosticCounter.VERIFIED_ACCEPT)
                if (overlay.isPendingAutomation && overlay.pendingAction == AutomationDecisionAction.AUTO_ACCEPT) {
                    soundManager.playAutoAcceptCashRegister(overlay.offer.id, latestSettings)
                }
                commitAcceptedOffer(
                    overlay = overlay,
                    decisionRequestedAt = result.decisionRequestedAt,
                    tapAt = result.nativeTapDispatchedAt,
                    verifiedAt = result.outcomeVerifiedAt,
                    logOutcomeEvent = !hasLoggedAccepted
                )
            }
            AutomationState.VERIFIED_DECLINED -> {
                performanceMonitor.increment(DiagnosticCounter.VERIFIED_DECLINE)
                if (overlay.isPendingAutomation && overlay.pendingAction == AutomationDecisionAction.AUTO_DECLINE) {
                    soundManager.playAutoDeclineFailure(overlay.offer.id, latestSettings)
                }
                commitDeclinedOffer(
                    overlay = overlay,
                    decisionRequestedAt = result.decisionRequestedAt,
                    tapAt = result.nativeTapDispatchedAt,
                    confirmAt = result.confirmationDispatchedAt,
                    verifiedAt = result.outcomeVerifiedAt,
                    logOutcomeEvent = !hasLoggedDeclined
                )
            }
            AutomationState.CANCELLED_BY_USER -> {
                _statusEvent.value = "Automated decision cancelled by driver"
            }
            else -> {
                if (result.dispatchCount == 0) {
                    performanceMonitor.increment(DiagnosticCounter.PRE_TAP_TIMEOUT)
                }
                val effectiveAction = requestedAction.takeIf {
                    it == AutomationDecisionAction.AUTO_ACCEPT || it == AutomationDecisionAction.AUTO_DECLINE
                } ?: overlay.ruleEvaluation.recommendedAction

                val blockedMsg = lastTapBlockedMessage?.takeIf {
                    System.currentTimeMillis() - lastTapBlockedAtMs <= 8_000L
                }
                if (blockedMsg != null) {
                    lastTapBlockedMessage = null
                }

                if (result.resultingOfferStatus == OfferStatus.OUTCOME_UNKNOWN &&
                    effectiveAction == AutomationDecisionAction.AUTO_DECLINE
                ) {
                    repository.recordLifecycleEvent(
                        offerId = overlay.offer.id,
                        anonymousOrderId = overlay.offer.anonymousOrderId,
                        eventType = "DECLINED_ASSUMED",
                        details = "Outcome unverified — recorded as Declined (${result.reason})",
                        timestamp = baseEventTs + result.timelineEvents.size
                    )
                    commitDeclinedOffer(
                        overlay = overlay,
                        decisionRequestedAt = result.decisionRequestedAt,
                        tapAt = result.nativeTapDispatchedAt,
                        confirmAt = result.confirmationDispatchedAt,
                        verifiedAt = result.outcomeVerifiedAt,
                        logOutcomeEvent = false
                    )
                    _statusEvent.value = blockedMsg ?: "Declined (${result.reason})"
                } else if (result.resultingOfferStatus == OfferStatus.OUTCOME_UNKNOWN &&
                    effectiveAction == AutomationDecisionAction.AUTO_ACCEPT
                ) {
                    repository.recordLifecycleEvent(
                        offerId = overlay.offer.id,
                        anonymousOrderId = overlay.offer.anonymousOrderId,
                        eventType = "ACCEPTED_ASSUMED",
                        details = "Outcome unverified — recorded as Accepted (${result.reason})",
                        timestamp = baseEventTs + result.timelineEvents.size
                    )
                    commitAcceptedOffer(
                        overlay = overlay,
                        decisionRequestedAt = result.decisionRequestedAt,
                        tapAt = result.nativeTapDispatchedAt,
                        verifiedAt = result.outcomeVerifiedAt,
                        logOutcomeEvent = false
                    )
                    _statusEvent.value = blockedMsg ?: "Accepted (${result.reason})"
                } else {
                    repository.updateOffer(
                        overlay.offer.copy(
                            status = result.resultingOfferStatus,
                            decisionRequestedAt = result.decisionRequestedAt,
                            nativeTapDispatchedAt = result.nativeTapDispatchedAt,
                            confirmationDispatchedAt = result.confirmationDispatchedAt,
                            outcomeVerifiedAt = result.outcomeVerifiedAt
                        )
                    )
                    hideAllOverlays()
                    _statusEvent.value = blockedMsg ?: result.reason
                }
            }
        }
    }

    private suspend fun commitAcceptedOffer(
        overlay: LiveOfferOverlayState,
        decisionRequestedAt: Long,
        tapAt: Long?,
        verifiedAt: Long?,
        logOutcomeEvent: Boolean = true
    ) {
        val now = verifiedAt ?: System.currentTimeMillis()
        val currentSettings = settingsStore.settingsFlow.first()
        val activeSession = repository.getActiveDeliverySession()
        val profile = repository.getSelectedProfileOrDefault()

        val shouldMergeIntoActiveStack = activeSession != null &&
            activeSession.id != overlay.offer.id &&
            activeSession.platform == overlay.offer.platform &&
            overlay.offer.isAddOn &&
            currentSettings.addOnRecognition

        if (shouldMergeIntoActiveStack) {
            val existingStops = repository.getStopsForSession(activeSession!!.id)
            val result = addonManager.acceptAddOn(
                activeParent = activeSession,
                existingStops = existingStops,
                addOnOffer = overlay.offer.copy(
                    isAddOn = true,
                    decisionRequestedAt = decisionRequestedAt,
                    nativeTapDispatchedAt = tapAt,
                    outcomeVerifiedAt = now
                ),
                profile = profile,
                now = now
            )
            repository.updateOffer(result.updatedParentSession)
            repository.updateOffer(result.linkedAddOnRecord)
            repository.upsertStops(result.allStops)
            repository.recordLifecycleEvent(
                activeSession.id,
                activeSession.anonymousOrderId,
                "ADDON_LINKED",
                "Merged ${overlay.offer.merchantName} (+$${String.format(Locale.US, "%.2f", overlay.offer.offeredPayout)}) into ${result.allStops.size}x stack",
                now
            )
            _statusEvent.value = "Added ${overlay.offer.merchantName} to current stack (${result.allStops.size} stops)"
        } else {
            // If a stale active session on the same platform was never cleared (e.g. driver
            // canceled/unassigned a stacked order inside DoorDash), close it cleanly before
            // starting this fresh standalone offer so the two orders never get confused or merged.
            if (activeSession != null &&
                activeSession.id != overlay.offer.id &&
                activeSession.platform == overlay.offer.platform &&
                !overlay.offer.isAddOn
            ) {
                cancelActiveSession(
                    session = activeSession,
                    reason = "Replaced by new standalone offer (${overlay.offer.merchantName})",
                    eventType = "AUTO_CANCELED_REPLACED",
                    now = now
                )
            }
            val accepted = overlay.offer.copy(
                status = OfferStatus.ACCEPTED,
                isAddOn = false,
                parentSessionId = null,
                decisionRequestedAt = decisionRequestedAt,
                nativeTapDispatchedAt = tapAt,
                outcomeVerifiedAt = now
            )
            repository.updateOffer(accepted)
            val stops = stackedManager.createInitialStopsForSession(
                parent = accepted,
                stopMerchants = overlay.parsed.stopMerchants,
                customerLabels = overlay.parsed.customerLabels,
                isMixedShoppingAndRestaurant = accepted.isMixedStack
            )
            repository.upsertStops(stops)
            if (logOutcomeEvent) {
                repository.recordLifecycleEvent(accepted.id, accepted.anonymousOrderId, "ACCEPTED", "Live offer accepted", now)
            }
            maybeTriggerCrossAppPauseForActiveDelivery(
                sessionId = accepted.id,
                anonymousOrderId = accepted.anonymousOrderId,
                activePlatform = accepted.platform,
                settings = currentSettings
            )
            multiAppReminderManager?.onDeliveryAccepted(
                sessionId = accepted.id,
                activePlatform = accepted.platform,
                isAddOn = false
            )
        }
        hideAllOverlays()
    }

    private suspend fun commitDeclinedOffer(
        overlay: LiveOfferOverlayState,
        decisionRequestedAt: Long,
        tapAt: Long?,
        confirmAt: Long?,
        verifiedAt: Long?,
        logOutcomeEvent: Boolean = true
    ) {
        val now = verifiedAt ?: System.currentTimeMillis()
        val declined = if (overlay.offer.isAddOn) {
            addonManager.declineAddOn(overlay.offer, now).copy(
                decisionRequestedAt = decisionRequestedAt,
                nativeTapDispatchedAt = tapAt,
                confirmationDispatchedAt = confirmAt
            )
        } else {
            overlay.offer.copy(
                status = OfferStatus.DECLINED,
                decisionRequestedAt = decisionRequestedAt,
                nativeTapDispatchedAt = tapAt,
                confirmationDispatchedAt = confirmAt,
                outcomeVerifiedAt = now
            )
        }
        repository.updateOffer(declined)
        if (logOutcomeEvent) {
            repository.recordLifecycleEvent(declined.id, declined.anonymousOrderId, "DECLINED", "Live offer declined", now)
        }
        hideAllOverlays()
    }

    /**
     * Observes live DoorDash, Uber Eats, and Shipt delivery screens for arrival stopwatch,
     * pickup verification, Shipt "Mark as delivered" slide-to-complete tracking, dropoff
     * completion corroboration, and final earnings summaries without bypassing any verification.
     */
    private suspend fun observeLiveDeliveryLifecycle(
        snapshot: CapturedScreenSnapshot,
        adapter: com.example.dashwise.capture.PlatformAdapter
    ) {
        val lower = snapshot.screenText.lowercase(Locale.US)

        // Dedicated Shipt Shopper lifecycle & "Mark as delivered" slide-to-complete workflow
        if (adapter is com.example.dashwise.capture.ShiptAdapter) {
            if (observeShiptDeliveryLifecycle(snapshot, adapter, lower)) {
                return
            }
        }

        val now = snapshot.capturedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        val currentThisDash = if (adapter.platform == DeliveryPlatform.DOORDASH) {
            com.example.dashwise.capture.DoorDashAdapter.extractThisDashTotal(snapshot.screenText)
        } else {
            null
        }
        val isDashPausedScreen = adapter.platform == DeliveryPlatform.DOORDASH &&
            lower.contains("dash paused") &&
            (lower.contains("resume") || lower.contains("ends at") || lower.contains("end"))

        // 0. Post-delivery Earnings Summary screen (e.g. DoorDash "This dash so far / This offer $14.25 / Continue dashing")
        // Reconcile and complete the EXISTING order card in place — never create a duplicate offer,
        // and never reconcile a 2nd/3rd unrelated order while lingering on the same summary screen!
        if (adapter.isEarningsSummaryScreen(snapshot)) {
            val activeForBaseline = repository.getActiveDeliverySession()?.takeIf { it.platform == adapter.platform }
            val baselineForSummary = activeForBaseline?.let { activeDashBaselineBySessionId[it.id] } ?: lastObservedDoorDashTotal
            val dashDeltaPayout = if (currentThisDash != null && baselineForSummary != null) {
                val delta = kotlin.math.round((currentThisDash - baselineForSummary) * 100.0) / 100.0
                delta.takeIf { it in 1.0..350.0 }
            } else {
                null
            }
            val verifiedOfferPayout = adapter.extractCompletedOfferPayout(snapshot) ?: dashDeltaPayout
            val summaryPayoutKey = "${adapter.platform.name}|${verifiedOfferPayout?.let { String.format(Locale.US, "%.2f", it) } ?: "none"}"
            val recentlyReconciledSameSummary = summaryPayoutKey == lastReconciledSummaryKey &&
                (now - lastReconciledSummaryAtMs) in 0L..SUMMARY_RECONCILE_COOLDOWN_MS &&
                repository.getActiveDeliverySession()?.platform != adapter.platform
            if (!recentlyReconciledSameSummary) {
                val target = findOrderToReconcileFromSummary(
                    platform = adapter.platform,
                    screenText = snapshot.screenText,
                    verifiedPayout = verifiedOfferPayout,
                    now = now
                )
                if (target != null && !target.status.isCompletedOrReconciled()) {
                    val openStopCount = repository.getStopsForSession(target.id).count { !it.status.isTerminal() }
                    val isStackedTarget = target.isStacked || openStopCount > 1
                    val hasFinalSummaryMarker = lower.contains("continue dashing") ||
                        lower.contains("this dash so far") ||
                        (lower.contains("offers accepted") && lower.contains("total online time"))
                    // Never close an entire stacked session from an intermediate single-stop receipt
                    // or a summary screen that lacks a verified payout matching the combined stack.
                    val isPrematurePartialStackSummary = isStackedTarget && (
                        !hasFinalSummaryMarker ||
                            verifiedOfferPayout == null ||
                            verifiedOfferPayout < (target.offeredPayout - 0.05)
                        )
                    if (!isPrematurePartialStackSummary) {
                        val summarySig = "summary|${target.id}|${verifiedOfferPayout?.let { String.format(Locale.US, "%.2f", it) } ?: "none"}"
                        if (summarySig != lastLifecycleSignature) {
                            lastLifecycleSignature = summarySig
                            lastReconciledSummaryKey = summaryPayoutKey
                            lastReconciledSummaryAtMs = now
                            activeDashBaselineBySessionId.remove(target.id)
                            firstIdleSeenAtBySessionId.remove(target.id)
                            if (lastIdleCanceledSessionId == target.id) {
                                lastIdleCanceledSessionId = null
                                lastIdleCanceledBaseline = null
                            }
                            completeAndReconcileWholeSessionFromSummary(
                                target = target,
                                verifiedPayout = verifiedOfferPayout,
                                capturedAt = now,
                                reopenCanceledStops = target.status == OfferStatus.CANCELED
                            )
                        }
                    }
                }
            }
            if (currentThisDash != null) {
                lastObservedDoorDashTotal = currentThisDash
            }
            hideVisualOverlayOnly()
            return
        }

        // Attach/promote a recently captured DoorDash/Uber offer if the driver accepted it directly in the platform app
        var active = repository.getActiveDeliverySession()

        // 0a. Corroborate completion when DoorDash moves straight to "Dash paused" or idle search
        // and the top "This dash" pill increases by the active delivery's payout (e.g. $26.40 -> $45.05 = +$18.65).
        val isPostDeliveryReturnScreen = isDashPausedScreen || adapter.isIdleSearchingScreen(snapshot)
        if (adapter.platform == DeliveryPlatform.DOORDASH && isPostDeliveryReturnScreen && currentThisDash != null) {
            if (active != null && active.platform == DeliveryPlatform.DOORDASH) {
                val baseline = activeDashBaselineBySessionId[active.id] ?: lastObservedDoorDashTotal
                if (baseline != null) {
                    val delta = kotlin.math.round((currentThisDash - baseline) * 100.0) / 100.0
                    if (delta >= 1.0 && delta <= 350.0 && delta >= (active.offeredPayout - 0.05)) {
                        activeDashBaselineBySessionId.remove(active.id)
                        firstIdleSeenAtBySessionId.remove(active.id)
                        lastObservedDoorDashTotal = currentThisDash
                        completeAndReconcileWholeSessionFromSummary(
                            target = active,
                            verifiedPayout = delta,
                            capturedAt = now
                        )
                        hideVisualOverlayOnly()
                        return
                    }
                }
            } else if (active == null &&
                lastIdleCanceledSessionId != null &&
                lastIdleCanceledBaseline != null &&
                (now - lastIdleCanceledAtMs) in 0L..(15 * 60_000L)
            ) {
                val delta = kotlin.math.round((currentThisDash - lastIdleCanceledBaseline!!) * 100.0) / 100.0
                val idleCanceled = repository.getOfferById(lastIdleCanceledSessionId!!)
                if (idleCanceled != null &&
                    idleCanceled.platform == DeliveryPlatform.DOORDASH &&
                    idleCanceled.status == OfferStatus.CANCELED &&
                    idleCanceled.confirmationDispatchedAt == null &&
                    delta >= 1.0 && delta <= 350.0 &&
                    delta >= (idleCanceled.offeredPayout - 0.05)
                ) {
                    lastIdleCanceledSessionId = null
                    lastIdleCanceledBaseline = null
                    lastObservedDoorDashTotal = currentThisDash
                    completeAndReconcileWholeSessionFromSummary(
                        target = idleCanceled,
                        verifiedPayout = delta,
                        capturedAt = now,
                        reopenCanceledStops = true
                    )
                    hideVisualOverlayOnly()
                    return
                }
            }
        }

        // 0b. Detect explicit order cancellation / unassign or return to idle offer search
        // so canceled single or stacked orders never stay active and swallow the next offer!
        if (active != null && active.platform == adapter.platform) {
            if (adapter.isUnassignedOrCanceledScreen(snapshot)) {
                activeDashBaselineBySessionId.remove(active.id)
                firstIdleSeenAtBySessionId.remove(active.id)
                cancelActiveSession(
                    session = active,
                    reason = "Order unassigned or canceled in ${adapter.platform.displayName}",
                    eventType = "CANCELED",
                    now = now
                )
                hideAllOverlays()
                return
            }
            val isIdleScreen = adapter.isIdleSearchingScreen(snapshot)
            if (!isIdleScreen) {
                firstIdleSeenAtBySessionId.remove(active.id)
            } else {
                val sessionStartedAt = active.outcomeVerifiedAt ?: active.createdAt
                val isPickedUpOrInTransit = active.status == OfferStatus.PICKUP_COMPLETED ||
                    active.status == OfferStatus.TRAVELING_TO_CUSTOMER ||
                    active.status == OfferStatus.ARRIVED_AT_CUSTOMER ||
                    active.status == OfferStatus.DROPOFF_VERIFICATION
                val shouldCancelForIdle = if (isPickedUpOrInTransit) {
                    val firstIdleAt = firstIdleSeenAtBySessionId.putIfAbsent(active.id, now) ?: now
                    (now - firstIdleAt) >= PICKED_UP_IDLE_CANCEL_CONFIRM_MS
                } else {
                    (now - sessionStartedAt) >= IDLE_CANCEL_GRACE_MS
                }
                if (shouldCancelForIdle) {
                    if (adapter.platform == DeliveryPlatform.DOORDASH) {
                        lastIdleCanceledSessionId = active.id
                        lastIdleCanceledBaseline = activeDashBaselineBySessionId[active.id] ?: lastObservedDoorDashTotal
                        lastIdleCanceledAtMs = now
                    }
                    activeDashBaselineBySessionId.remove(active.id)
                    firstIdleSeenAtBySessionId.remove(active.id)
                    cancelActiveSession(
                        session = active,
                        reason = "Returned to idle offer search in ${adapter.platform.displayName} — cleared active delivery",
                        eventType = "AUTO_CANCELED_IDLE",
                        now = now
                    )
                    if (currentThisDash != null) {
                        lastObservedDoorDashTotal = currentThisDash
                    }
                    hideVisualOverlayOnly()
                    return
                }
                if (currentThisDash != null) {
                    lastObservedDoorDashTotal = currentThisDash
                }
                hideVisualOverlayOnly()
                return
            }
        }

        val hasRouteEntries = adapter.platform == DeliveryPlatform.DOORDASH && (
            OfferParser.extractDoorDashRouteDropoffCount(snapshot.screenText) > 0 ||
                OfferParser.extractDoorDashRoutePickups(snapshot.screenText).isNotEmpty()
            )
        val hasDeliverByContactCard = adapter.platform == DeliveryPlatform.DOORDASH && (
            (lower.contains("deliver by") && (lower.contains("call") || lower.contains("message") || lower.contains("arrived"))) ||
                ((lower.contains("call") && lower.contains("message")) &&
                    (lower.contains("arrived") || lower.contains("leave at door") || lower.contains("hand it to me")))
            )
        val isActiveDeliveryScreen = hasRouteEntries ||
            hasDeliverByContactCard ||
            lower.contains("waiting for order") ||
            lower.contains("confirm pickup") ||
            lower.contains("pick up order") ||
            lower.contains("pick up by") ||
            lower.contains("pickup by") ||
            lower.contains("pick up at") ||
            lower.contains("pickup at") ||
            lower.contains("verify order") ||
            lower.contains("verify items") ||
            lower.contains("scan receipt") ||
            lower.contains("arrived at store") ||
            lower.contains("arrived at pickup") ||
            lower.contains("arrived at restaurant") ||
            lower.contains("start shopping") ||
            lower.contains("start shop") ||
            lower.contains("head to store") ||
            lower.contains("shopping list") ||
            lower.contains("process order") ||
            lower.contains("deliver order") ||
            lower.contains("drop order") ||
            lower.contains("release order") ||
            lower.contains("proceed to checkout") ||
            lower.contains("start delivery") ||
            lower.contains("picked up") ||
            lower.contains("deliver to") ||
            lower.contains("head to customer") ||
            lower.contains("drop-off instructions") ||
            lower.contains("drop off at") ||
            lower.contains("drop-off at") ||
            lower.contains("complete delivery steps") ||
            lower.contains("complete delivery") ||
            lower.contains("confirm dropoff") ||
            lower.contains("leave at door") ||
            lower.contains("hand it to me") ||
            lower.contains("meet at door") ||
            lower.contains("meet outside") ||
            lower.contains("enter pin") ||
            lower.contains("pin required") ||
            lower.contains("verify id") ||
            lower.contains("waybill") ||
            lower.contains("jump to this task") ||
            lower.contains("current task") ||
            lower.contains("start pickup") ||
            lower.contains("your route") ||
            lower.contains("stops remaining") ||
            lower.contains("pause after last stop") ||
            (lower.contains("navigate") && (lower.contains("this dash") || lower.contains("deliver by") || lower.contains("directions")))

        if (active == null && isActiveDeliveryScreen) {
            active = if (adapter.platform == DeliveryPlatform.SHIPT) {
                promotePendingShiptPreviewToActive(now, snapshot.screenText)
                    ?: promoteRecentOpenOfferToActiveDelivery(adapter.platform, now, snapshot.screenText)
            } else {
                promoteRecentOpenOfferToActiveDelivery(adapter.platform, now, snapshot.screenText)
            }
        } else if (active != null && isActiveDeliveryScreen) {
            active = reconcileActiveStackFromRouteScreen(active, snapshot.screenText, lower, now)
            active = mergePendingAcceptedAddOnIfObserved(active, snapshot.screenText, lower, now)
            active = repairActiveMerchantNameFromPickupScreen(active, snapshot.screenText, lower)
            attachCustomerNamesToActiveStops(active, snapshot.screenText)
        }
        if (currentThisDash != null && !isDashPausedScreen) {
            if (active != null && active.platform == DeliveryPlatform.DOORDASH) {
                activeDashBaselineBySessionId.putIfAbsent(active.id, currentThisDash)
            }
            lastObservedDoorDashTotal = currentThisDash
        }
        val activeSession = active ?: return
        if (isActiveDeliveryScreen && activeSession.platform == adapter.platform) {
            maybeTriggerCrossAppPauseForActiveDelivery(
                sessionId = activeSession.id,
                anonymousOrderId = activeSession.anonymousOrderId,
                activePlatform = activeSession.platform,
                settings = settingsStore.settingsFlow.first()
            )
        }

        val nextIncompleteStopIdx = repository.getStopsForSession(activeSession.id)
            .firstOrNull { !it.status.isTerminal() }
            ?.stopIndex ?: 0
        val sig = "${activeSession.id}|stop$nextIncompleteStopIdx|${lower.take(120).hashCode()}"
        if (sig == lastLifecycleSignature) return

        // 1. Arrived at merchant -> start waiting stopwatch (DoorDash + Uber Driver + Shipt)
        if (activeSession.arrivedAtMerchantAt == null &&
            (lower.contains("waiting for order") ||
                lower.contains("confirm pickup") ||
                lower.contains("pick up order") ||
                lower.contains("pick up at") ||
                lower.contains("pickup at") ||
                lower.contains("verify order") ||
                lower.contains("order not ready") ||
                lower.contains("arrived at store") ||
                lower.contains("arrived at pickup") ||
                lower.contains("arrived at restaurant") ||
                lower.contains("start shopping") ||
                lower.contains("start shop"))
        ) {
            lastLifecycleSignature = sig
            val res = lifecycleEngine.transitionTo(activeSession, OfferStatus.ARRIVED_AT_MERCHANT, now)
            repository.updateOffer(res.updatedOffer)
            repository.recordLifecycleEvent(activeSession.id, activeSession.anonymousOrderId, res.eventType, res.details, now)
            return
        }

        // 2. Verified pickup -> stop waiting stopwatch (DoorDash + Uber Driver + Shipt)
        if (activeSession.pickedUpAt == null &&
            (lower.contains("start delivery") ||
                lower.contains("picked up") ||
                lower.contains("deliver to") ||
                lower.contains("head to customer") ||
                lower.contains("drop-off instructions") ||
                lower.contains("drop off at") ||
                lower.contains("drop-off at") ||
                lower.contains("complete delivery steps") ||
                lower.contains("complete delivery") ||
                lower.contains("confirm dropoff") ||
                lower.contains("deliver order") ||
                lower.contains("leave at door") ||
                lower.contains("hand it to me") ||
                lower.contains("meet at door") ||
                lower.contains("meet outside") ||
                lower.contains("enter pin") ||
                lower.contains("pin required"))
        ) {
            lastLifecycleSignature = sig
            val res = lifecycleEngine.transitionTo(activeSession, OfferStatus.PICKUP_COMPLETED, now)
            repository.updateOffer(res.updatedOffer)
            repository.recordLifecycleEvent(activeSession.id, activeSession.anonymousOrderId, res.eventType, res.details, now)
            return
        }

        // 3. Positive earnings summary / delivery completed screen corroboration
        val earningsMatch = FINAL_EARNINGS_REGEX.find(snapshot.screenText)
        val hasCompletionEvidence = earningsMatch != null ||
            lower.contains("trip complete") ||
            lower.contains("delivery complete") ||
            lower.contains("delivery completed") ||
            lower.contains("thanks for delivering") ||
            lower.contains("dropoff complete") ||
            lower.contains("drop-off complete") ||
            lower.contains("completed delivery") ||
            lower.contains("order completed") ||
            lower.contains("order delivered") ||
            lower.contains("marked as delivered") ||
            lower.contains("you earned")

        if (hasCompletionEvidence && !lower.contains("receipt") && !lower.contains("take photo of receipt")) {
            lastLifecycleSignature = sig
            completeNextStopForSession(
                active = activeSession,
                verifiedPayout = earningsMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull(),
                capturedAt = now,
                evidenceKind = CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED
            )
        }
    }

    /**
     * Marks an active delivery session (and any non-terminal child stops / linked add-ons) as
     * CANCELED so canceled or unassigned orders cannot linger and corrupt the next offer or stack.
     */
    private suspend fun cancelActiveSession(
        session: OfferEntity,
        reason: String,
        eventType: String,
        now: Long
    ) {
        val canceledParent = session.copy(
            status = OfferStatus.CANCELED,
            outcomeVerifiedAt = now
        )
        repository.updateOffer(canceledParent)

        val stops = repository.getStopsForSession(session.id)
        val canceledStops = stops.map { stop ->
            if (!stop.status.isTerminal()) {
                stop.copy(status = com.example.dashwise.model.StopStatus.CANCELED)
            } else {
                stop
            }
        }
        if (canceledStops != stops) {
            repository.upsertStops(canceledStops)
        }

        val childAddOns = repository.getAllOffersSnapshot().filter {
            it.parentSessionId == session.id && !it.status.isCompletedOrReconciled() && it.status != OfferStatus.CANCELED
        }
        childAddOns.forEach { child ->
            repository.updateOffer(child.copy(status = OfferStatus.CANCELED, outcomeVerifiedAt = now))
        }

        repository.recordLifecycleEvent(session.id, session.anonymousOrderId, eventType, reason, now)
        lastLifecycleSignature = null
        multiAppReminderManager?.onDeliveryFinished(session.id, canceled = true)
        _statusEvent.value = "Cleared canceled order: ${session.merchantName}"
    }

    /**
     * When DoorDash's "Your route" screen is visible (showing exact Pickup stores like
     * "IHOP (4507)" + "Wawa (0692)" or "Taco Bell - 004775" + "McDonald's"), updates
     * duplicated/mislabeled store names on existing stops in place WITHOUT adding phantom stops.
     */
    private suspend fun reconcileActiveStackFromRouteScreen(
        active: OfferEntity,
        rawScreenText: String,
        lowerScreenText: String,
        now: Long = System.currentTimeMillis()
    ): OfferEntity {
        if (active.platform != DeliveryPlatform.DOORDASH) return active
        val routePickups = OfferParser.extractDoorDashRoutePickups(rawScreenText)
        if (routePickups.size < 2 && !lowerScreenText.contains("your route")) return active
        if (routePickups.isEmpty()) return active

        val existingStops = repository.getStopsForSession(active.id)

        // Guard against stale canceled session (e.g. "Chili's Grill & Bar") getting overwritten by
        // a brand-new unrelated active route ("Food Lion Alcohol" + "Wawa Drive")!
        val activeNames = (active.merchantName.split(" + ") + existingStops.map { it.merchantName })
            .map { com.example.dashwise.model.BlockedMerchant.normalizeMerchantKey(it) }
            .filter { it.length >= 3 }
            .distinct()
        val hasValidActiveStore = activeNames.isNotEmpty() &&
            active.merchantName != "Unknown Merchant" &&
            !OfferParser.isUiChromeLabel(active.merchantName)
        val routeMatchesActive = routePickups.any { pickup ->
            val pKey = com.example.dashwise.model.BlockedMerchant.normalizeMerchantKey(pickup)
            pKey.length >= 3 && activeNames.any { aKey -> pKey.contains(aKey) || aKey.contains(pKey) }
        }
        if (hasValidActiveStore && !routeMatchesActive && routePickups.size >= 2) {
            val matchingOpenOffer = repository.getAllOffersSnapshot().firstOrNull { offer ->
                offer.id != active.id &&
                    offer.platform == DeliveryPlatform.DOORDASH &&
                    !offer.isAddOn &&
                    offer.parentSessionId == null &&
                    offer.status in setOf(
                        OfferStatus.OFFER_VERIFIED,
                        OfferStatus.OFFER_RECEIVED,
                        OfferStatus.NEEDS_REVIEW
                    ) &&
                    offer.offeredPayout > 0.0 &&
                    (now - offer.createdAt) in 0L..(30 * 60_000L) &&
                    routePickups.any { pickup ->
                        val pKey = com.example.dashwise.model.BlockedMerchant.normalizeMerchantKey(pickup)
                        val oKeys = offer.merchantName.split(" + ")
                            .map { com.example.dashwise.model.BlockedMerchant.normalizeMerchantKey(it) }
                            .filter { it.length >= 3 }
                        pKey.length >= 3 && oKeys.any { oKey -> pKey.contains(oKey) || oKey.contains(pKey) }
                    }
            }
            if (matchingOpenOffer != null) {
                cancelActiveSession(
                    session = active,
                    reason = "Route screen shows different active stores (${routePickups.joinToString(" + ")}) — switching to ${matchingOpenOffer.merchantName}",
                    eventType = "AUTO_CANCELED_REPLACED",
                    now = now
                )
                val promoted = matchingOpenOffer.copy(
                    status = OfferStatus.ACCEPTED,
                    outcomeVerifiedAt = matchingOpenOffer.outcomeVerifiedAt ?: now
                )
                repository.updateOffer(promoted)
                val extractedCustomerNames = OfferParser.extractDoorDashCustomerNames(rawScreenText)
                val targetDropoffs = maxOf(promoted.dropoffCount, OfferParser.extractDoorDashRouteDropoffCount(rawScreenText)).coerceAtLeast(1)
                val resolvedCustomerLabels = (1..targetDropoffs).map { idx ->
                    extractedCustomerNames.getOrNull(idx - 1) ?: "Customer $idx"
                }
                val initialStops = stackedManager.createInitialStopsForSession(
                    parent = promoted,
                    stopMerchants = routePickups,
                    customerLabels = resolvedCustomerLabels,
                    isMixedShoppingAndRestaurant = promoted.isMixedStack || lowerScreenText.contains("shop •")
                )
                repository.upsertStops(initialStops)
                repository.recordLifecycleEvent(
                    promoted.id,
                    promoted.anonymousOrderId,
                    "ACCEPTED",
                    "Promoted standalone stack from DoorDash active route screen",
                    now
                )
                val updatedParent = promoted.copy(
                    merchantName = routePickups.take(3).joinToString(" + "),
                    pickupCount = maxOf(promoted.pickupCount, routePickups.size),
                    dropoffCount = maxOf(promoted.dropoffCount, OfferParser.extractDoorDashRouteDropoffCount(rawScreenText)),
                    isStacked = true
                )
                repository.updateOffer(updatedParent)
                return updatedParent
            }
            // Never corrupt a valid active session's merchant names with unrelated route stores
            return active
        }

        if (existingStops.size < 2 || routePickups.size < 2) return active

        val updatedStops = existingStops.mapIndexed { idx, stop ->
            val targetMerchant = routePickups.getOrNull(idx) ?: return@mapIndexed stop
            val stopHasBadOrDuplicateMerchant = OfferParser.isUiChromeLabel(stop.merchantName) ||
                OfferParser.isCustomerOrMenuItemLabel(stop.merchantName) ||
                (idx > 0 && stop.merchantName.equals(existingStops[0].merchantName, ignoreCase = true) &&
                    !targetMerchant.equals(routePickups[0], ignoreCase = true))
            if (stopHasBadOrDuplicateMerchant) {
                stop.copy(merchantName = targetMerchant)
            } else {
                stop
            }
        }

        val combinedMerchant = routePickups.take(3).joinToString(" + ")
        val parentChanged = !active.merchantName.equals(combinedMerchant, ignoreCase = true)
        val stopsChanged = updatedStops != existingStops
        if (!parentChanged && !stopsChanged) return active

        if (stopsChanged) {
            repository.upsertStops(updatedStops)
        }
        return if (parentChanged) {
            val updatedParent = active.copy(
                merchantName = combinedMerchant,
                pickupCount = maxOf(active.pickupCount, routePickups.size)
            )
            repository.updateOffer(updatedParent)
            updatedParent
        } else {
            active
        }
    }

    /**
     * Extracts customer names from active DoorDash route / "Start pickup" screens and attaches
     * them directly to existing delivery stops that still have generic placeholder labels
     * ("Customer 1", "Customer 2", etc.). Never creates new cards, never alters payout/mileage,
     * and never logs raw customer names into diagnostics or lifecycle events.
     */
    private suspend fun attachCustomerNamesToActiveStops(
        active: OfferEntity,
        rawScreenText: String
    ) {
        if (active.platform != DeliveryPlatform.DOORDASH) return
        val extractedNames = OfferParser.extractDoorDashCustomerNames(rawScreenText)
        if (extractedNames.isEmpty()) return

        val stops = repository.getStopsForSession(active.id)
        if (stops.isEmpty()) return

        val merchantNamesLower = (listOf(active.merchantName) + stops.map { it.merchantName })
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .toSet()

        val alreadyUsedLower = stops
            .filterNot { OfferParser.isGenericCustomerPlaceholder(it.customerLabel) }
            .map { it.customerLabel.lowercase(Locale.US) }
            .toMutableSet()

        val remainingNames = extractedNames.filter { name ->
            val lowerName = name.lowercase(Locale.US)
            lowerName !in alreadyUsedLower && lowerName !in merchantNamesLower
        }.toMutableList()
        if (remainingNames.isEmpty()) return

        // If the screen shows the exact same count of names as stops, match positionally by stop index
        val positionalMatch = extractedNames.size == stops.size
        var changed = false
        val updatedStops = stops.mapIndexed { idx, stop ->
            if (!OfferParser.isGenericCustomerPlaceholder(stop.customerLabel)) {
                stop
            } else {
                val chosenName = if (positionalMatch) {
                    extractedNames.getOrNull(idx)?.takeIf {
                        val lowerName = it.lowercase(Locale.US)
                        lowerName !in alreadyUsedLower && lowerName !in merchantNamesLower
                    }
                } else {
                    remainingNames.firstOrNull()
                }
                if (chosenName != null) {
                    alreadyUsedLower.add(chosenName.lowercase(Locale.US))
                    remainingNames.removeAll { it.equals(chosenName, ignoreCase = true) }
                    changed = true
                    stop.copy(customerLabel = chosenName)
                } else {
                    stop
                }
            }
        }
        if (changed) {
            repository.upsertStops(updatedStops)
        }
    }

    /**
     * Detects when the driver accepted a genuine add-on directly inside DoorDash / Uber Driver
     * (without tapping DashWise's overlay) and merges it into the active delivery card as a stack.
     *
     * STRICT ANTI-PHANTOM INVARIANTS:
     * 1. Only merges offers explicitly captured as add-ons (`offer.isAddOn == true`) AFTER this
     *    active session started (`offer.createdAt >= active.createdAt`) within 5 minutes.
     * 2. Never grabs declined/ignored pre-session offers or merges the same add-on twice.
     * 3. Never exceeds the visible order/dropoff count shown on DoorDash's pickup or "Your route" screen
     *    (e.g. a "2 orders" pickup screen can NEVER create a phantom 3rd stop!).
     * 4. Never scrapes customer names ("Mone't G") or menu items ("Chipotle Sauce") as add-on merchants.
     */
    private suspend fun mergePendingAcceptedAddOnIfObserved(
        active: OfferEntity,
        rawScreenText: String,
        lowerScreenText: String,
        now: Long
    ): OfferEntity {
        val currentSettings = settingsStore.settingsFlow.first()
        if (!currentSettings.addOnRecognition) return active

        val existingStops = repository.getStopsForSession(active.id)
        val mergedSourceIds = existingStops.mapNotNull { it.sourceOfferId }.toSet()

        // If the active platform screen explicitly states the total order/dropoff count (e.g. "2 orders"
        // or "Your route" with 2 "Drop off •" rows), NEVER merge beyond that count!
        val routeDropoffCount = OfferParser.extractDoorDashRouteDropoffCount(rawScreenText).takeIf { it > 0 }
        val explicitOrdersOnScreen = Regex("""\b(\d)\s*(?:orders?|deliveries)\b""", RegexOption.IGNORE_CASE)
            .find(lowerScreenText)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val visibleOrderCount = routeDropoffCount ?: explicitOrdersOnScreen
        if (visibleOrderCount != null && existingStops.size >= visibleOrderCount) {
            return active
        }

        val candidate = repository.getAllOffersSnapshot().firstOrNull { offer ->
            offer.id != active.id &&
                offer.id !in mergedSourceIds &&
                offer.platform == active.platform &&
                offer.parentSessionId == null &&
                offer.isAddOn &&
                offer.createdAt >= active.createdAt &&
                offer.confirmationDispatchedAt == null &&
                offer.status in setOf(
                    OfferStatus.OFFER_VERIFIED,
                    OfferStatus.OFFER_RECEIVED,
                    OfferStatus.NEEDS_REVIEW
                ) &&
                offer.offeredPayout > 0.0 &&
                !OfferParser.isCustomerOrMenuItemLabel(offer.merchantName) &&
                (now - offer.createdAt) in 0L..(5 * 60_000L)
        } ?: return active

        val merchantLower = candidate.merchantName.lowercase(Locale.US)
        val candidateMerchantValid = !OfferParser.isUiChromeLabel(candidate.merchantName) &&
            !OfferParser.isCustomerOrMenuItemLabel(candidate.merchantName) &&
            candidate.merchantName.firstOrNull()?.isLowerCase() != true &&
            merchantLower.length >= 3
        val merchantMentionedOnScreen = candidateMerchantValid &&
            !active.merchantName.contains(candidate.merchantName, ignoreCase = true) &&
            lowerScreenText.contains(merchantLower)

        val screenShowsMoreOrdersThanTracked = visibleOrderCount != null &&
            visibleOrderCount > existingStops.size

        val isPickupNavScreen = (lowerScreenText.contains("pick up by") ||
            lowerScreenText.contains("pickup by") ||
            lowerScreenText.contains("navigate")) &&
            !lowerScreenText.contains("start pickup") &&
            !lowerScreenText.contains("frequently missed")
        val newStoreOnPickupNavScreen = if (!candidateMerchantValid && isPickupNavScreen) {
            val parsedScreenMerchant = offerParser.parse(rawScreenText, active.platform).merchantName
            !OfferParser.isUiChromeLabel(parsedScreenMerchant) &&
                !OfferParser.isCustomerOrMenuItemLabel(parsedScreenMerchant) &&
                parsedScreenMerchant.firstOrNull()?.isLowerCase() != true &&
                parsedScreenMerchant.length >= 3 &&
                !active.merchantName.contains(parsedScreenMerchant, ignoreCase = true) &&
                existingStops.none { it.merchantName.equals(parsedScreenMerchant, ignoreCase = true) }
        } else {
            false
        }

        val sameStoreSecondPickup = candidateMerchantValid &&
            candidate.merchantName.equals(active.merchantName, ignoreCase = true) &&
            active.pickedUpAt != null &&
            existingStops.size < 2 &&
            candidate.createdAt > active.createdAt &&
            (lowerScreenText.contains("waiting for order") ||
                lowerScreenText.contains("confirm pickup") ||
                lowerScreenText.contains("verify order") ||
                lowerScreenText.contains("pick up order") ||
                lowerScreenText.contains("arrived at store"))

        if (!merchantMentionedOnScreen &&
            !screenShowsMoreOrdersThanTracked &&
            !newStoreOnPickupNavScreen &&
            !sameStoreSecondPickup
        ) {
            return active
        }

        // Only repair the candidate's merchant if it was Unknown/UI-chrome AND the route/pickup screen
        // yields a genuinely validated store name (never customer names or food items!).
        val resolvedMerchant = if (!candidateMerchantValid) {
            val routePickups = OfferParser.extractDoorDashRoutePickups(rawScreenText)
            val newRouteStore = routePickups.firstOrNull { store ->
                !active.merchantName.contains(store, ignoreCase = true)
            }
            val parsedScreenMerchant = offerParser.parse(rawScreenText, active.platform).merchantName
                .takeIf { !OfferParser.isUiChromeLabel(it) && !OfferParser.isCustomerOrMenuItemLabel(it) }
            newRouteStore ?: parsedScreenMerchant ?: candidate.merchantName
        } else {
            candidate.merchantName
        }

        val profile = repository.getSelectedProfileOrDefault()
        val result = addonManager.acceptAddOn(
            activeParent = active,
            existingStops = existingStops,
            addOnOffer = candidate.copy(
                merchantName = resolvedMerchant,
                isAddOn = true
            ),
            profile = profile,
            now = now
        )
        repository.updateOffer(result.updatedParentSession)
        repository.updateOffer(result.linkedAddOnRecord)
        repository.upsertStops(result.allStops)
        repository.recordLifecycleEvent(
            active.id,
            active.anonymousOrderId,
            "ADDON_LINKED",
            "Merged directly accepted add-on $resolvedMerchant (+$${String.format(Locale.US, "%.2f", candidate.offeredPayout)}) into ${result.allStops.size}x stack",
            now
        )
        _statusEvent.value = "Added $resolvedMerchant to current stack (${result.allStops.size} stops)"
        return result.updatedParentSession
    }

    private suspend fun repairActiveMerchantNameFromPickupScreen(
        active: OfferEntity,
        rawScreenText: String,
        lowerScreenText: String
    ): OfferEntity {
        val needsRepair = OfferParser.isUiChromeLabel(active.merchantName) ||
            OfferParser.isCustomerOrMenuItemLabel(active.merchantName) ||
            active.merchantName.firstOrNull()?.isLowerCase() == true
        if (!needsRepair) return active

        val isPickupScreen = lowerScreenText.contains("pick up by") ||
            lowerScreenText.contains("pickup by") ||
            lowerScreenText.contains("pick up at") ||
            lowerScreenText.contains("store notes") ||
            lowerScreenText.contains("confirm pickup") ||
            lowerScreenText.contains("waiting for order") ||
            lowerScreenText.contains("start shopping") ||
            lowerScreenText.contains("start shop") ||
            lowerScreenText.contains("shopping list") ||
            lowerScreenText.contains("arrived")
        if (!isPickupScreen) return active

        val parsedScreen = offerParser.parse(rawScreenText, active.platform)
        val screenMerchant = parsedScreen.merchantName
            .takeIf { !OfferParser.isUiChromeLabel(it) && !OfferParser.isCustomerOrMenuItemLabel(it) }
            ?: return active

        val repaired = active.copy(
            merchantName = screenMerchant,
            merchantLocationId = parsedScreen.merchantLocationId
        )
        repository.updateOffer(repaired)
        val stops = repository.getStopsForSession(active.id)
        val repairedStops = stops.map { stop ->
            if (OfferParser.isUiChromeLabel(stop.merchantName) ||
                OfferParser.isCustomerOrMenuItemLabel(stop.merchantName) ||
                stop.merchantName.firstOrNull()?.isLowerCase() == true ||
                stop.merchantName.equals(active.merchantName, ignoreCase = true)
            ) {
                stop.copy(merchantName = screenMerchant)
            } else {
                stop
            }
        }
        if (repairedStops != stops) {
            repository.upsertStops(repairedStops)
        }
        return repaired
    }

    private suspend fun promoteRecentOpenOfferToActiveDelivery(
        platform: DeliveryPlatform,
        now: Long,
        rawScreenText: String? = null,
        maxAgeMs: Long = 2 * 3_600_000L
    ): OfferEntity? {
        val openOffers = repository.getAllOffersSnapshot().filter { offer ->
            offer.platform == platform &&
                offer.parentSessionId == null &&
                offer.status in setOf(OfferStatus.OFFER_VERIFIED, OfferStatus.OFFER_RECEIVED, OfferStatus.NEEDS_REVIEW) &&
                offer.offeredPayout > 0.0 &&
                (now - offer.createdAt) <= maxAgeMs
        }
        val candidate = openOffers.firstOrNull { !it.isAddOn } ?: openOffers.firstOrNull() ?: return null

        val screenMerchant = rawScreenText?.let { offerParser.parse(it, platform).merchantName }
            ?.takeIf { !OfferParser.isUiChromeLabel(it) && !OfferParser.isCustomerOrMenuItemLabel(it) }
        val repairedMerchant = if (screenMerchant != null &&
            (OfferParser.isUiChromeLabel(candidate.merchantName) ||
                OfferParser.isCustomerOrMenuItemLabel(candidate.merchantName) ||
                candidate.merchantName.firstOrNull()?.isLowerCase() == true)
        ) {
            screenMerchant
        } else {
            candidate.merchantName
        }

        val promoted = candidate.copy(
            merchantName = repairedMerchant,
            status = OfferStatus.ACCEPTED,
            outcomeVerifiedAt = candidate.outcomeVerifiedAt ?: now
        )
        repository.updateOffer(promoted)
        if (repository.getStopsForSession(promoted.id).isEmpty()) {
            val stopMerchants = promoted.merchantName
                .split(" + ")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .ifEmpty { listOf(promoted.merchantName) }
            val extractedNames = if (platform == DeliveryPlatform.DOORDASH && rawScreenText != null) {
                OfferParser.extractDoorDashCustomerNames(rawScreenText)
            } else {
                emptyList()
            }
            val stops = stackedManager.createInitialStopsForSession(
                parent = promoted,
                stopMerchants = stopMerchants,
                customerLabels = (1..promoted.dropoffCount.coerceAtLeast(1)).map { idx ->
                    extractedNames.getOrNull(idx - 1) ?: "Customer $idx"
                },
                isMixedShoppingAndRestaurant = promoted.isMixedStack
            )
            repository.upsertStops(stops)
        }
        repository.recordLifecycleEvent(
            promoted.id,
            promoted.anonymousOrderId,
            "ACCEPTED",
            "Promoted existing offer card to active delivery (${platform.displayName})",
            now
        )
        maybeTriggerCrossAppPauseForActiveDelivery(
            sessionId = promoted.id,
            anonymousOrderId = promoted.anonymousOrderId,
            activePlatform = promoted.platform,
            settings = settingsStore.settingsFlow.first()
        )
        multiAppReminderManager?.onDeliveryAccepted(
            sessionId = promoted.id,
            activePlatform = promoted.platform,
            isAddOn = promoted.isAddOn
        )
        return promoted
    }

    private suspend fun findOrderToReconcileFromSummary(
        platform: DeliveryPlatform,
        screenText: String,
        verifiedPayout: Double?,
        now: Long
    ): OfferEntity? {
        repository.getActiveDeliverySession()?.takeIf { it.platform == platform }?.let { return it }

        val lowerScreen = screenText.lowercase(Locale.US)
        val candidates = repository.getAllOffersSnapshot().filter { offer ->
            offer.platform == platform &&
                !offer.status.isCompletedOrReconciled() &&
                offer.status != OfferStatus.DECLINED &&
                offer.status != OfferStatus.CANCELED &&
                offer.status != OfferStatus.OUTCOME_UNKNOWN &&
                // Never reconcile an offer that had a Decline confirmation tapped on it!
                offer.confirmationDispatchedAt == null &&
                offer.offeredPayout > 0.0 &&
                (now - offer.createdAt) <= 90 * 60_000L
        }
        if (candidates.isEmpty()) return null

        // Only allow an unaccepted offer to reconcile if it has NO automation tap history AND
        // positively matches the summary's merchant name or exact payout. Never blindly grab
        // an arbitrary unaccepted offer via candidates.firstOrNull()!
        val eligibleUnaccepted = candidates.filter { it.nativeTapDispatchedAt == null }

        // Prefer matching merchant mentioned on the summary (e.g. "Panda Express (3058)")
        eligibleUnaccepted.firstOrNull { offer ->
            !OfferParser.isUiChromeLabel(offer.merchantName) &&
                offer.merchantName.length >= 3 &&
                lowerScreen.contains(offer.merchantName.lowercase(Locale.US))
        }?.let { return it }

        // Next prefer exact matching offered payout (e.g. driver accepted directly inside platform app)
        if (verifiedPayout != null && verifiedPayout > 0.0) {
            eligibleUnaccepted.firstOrNull { offer ->
                kotlin.math.abs(offer.offeredPayout - verifiedPayout) <= 0.01
            }?.let { return it }
        }

        // Only fall back to most recent candidate if it was genuinely accepted/in-progress
        return candidates.firstOrNull { it.status.isActiveDelivery() }
    }

    private suspend fun completeAndReconcileWholeSessionFromSummary(
        target: OfferEntity,
        verifiedPayout: Double?,
        capturedAt: Long,
        reopenCanceledStops: Boolean = false
    ) {
        var stops = repository.getStopsForSession(target.id)
        if (stops.isEmpty()) {
            stops = stackedManager.createInitialStopsForSession(
                parent = target,
                stopMerchants = listOf(target.merchantName),
                customerLabels = (1..target.dropoffCount.coerceAtLeast(1)).map { "Customer $it" },
                isMixedShoppingAndRestaurant = target.isMixedStack
            )
            repository.upsertStops(stops)
        }

        var currentParent = if (reopenCanceledStops && target.status == OfferStatus.CANCELED) {
            target.copy(status = OfferStatus.ACCEPTED)
        } else {
            target
        }
        var currentStops = if (reopenCanceledStops) {
            stops.map { stop ->
                if (stop.status == com.example.dashwise.model.StopStatus.CANCELED) {
                    stop.copy(status = com.example.dashwise.model.StopStatus.IN_PROGRESS)
                } else {
                    stop
                }
            }
        } else {
            stops
        }
        for (stop in currentStops.filter { !it.status.isTerminal() }) {
            val update = stackedManager.markStopDelivered(
                parent = currentParent,
                stops = currentStops,
                stopId = stop.id,
                evidence = CompletionEvidence(
                    kind = CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED,
                    corroboratedByPlatformCompletion = true,
                    evidenceKey = "summary_${target.id}_${stop.stopIndex}_${capturedAt / 5000}"
                )
            )
            currentParent = update.updatedParent
            currentStops = update.updatedStops
        }
        repository.upsertStops(currentStops)

        val finalPayout = verifiedPayout?.takeIf { it > 0.0 } ?: currentParent.effectivePayout
        val reconciled = earningsEngine.reconcileFinalPayout(
            offer = currentParent.copy(
                status = OfferStatus.COMPLETED,
                completedAt = currentParent.completedAt ?: capturedAt
            ),
            verifiedFinalPayout = finalPayout,
            now = capturedAt
        )
        repository.updateOffer(reconciled)
        repository.recordLifecycleEvent(
            reconciled.id,
            reconciled.anonymousOrderId,
            "EARNINGS_RECONCILED",
            "Reconciled final payout $${String.format(Locale.US, "%.2f", finalPayout)} from platform summary",
            capturedAt
        )

        if (reconciled.isStacked || currentStops.size > 1) {
            performanceMonitor.increment(DiagnosticCounter.STACKED_COMPLETION_SUCCESS)
        } else {
            performanceMonitor.increment(DiagnosticCounter.SINGLE_COMPLETION_SUCCESS)
        }
        val currentSettings = settingsStore.settingsFlow.first()
        if (currentSettings.daiObservationEnabled) {
            daiEngine.buildObservationFromCompletedOffer(reconciled)?.let { obs ->
                repository.recordMerchantObservation(obs)
            }
        }
        maybeTriggerAutoResumeAfterCompletion(reconciled.id, reconciled.platform)
        multiAppReminderManager?.onDeliveryFinished(reconciled.id, canceled = false)
        _statusEvent.value = "Completed & reconciled ${reconciled.merchantName} ($${String.format(Locale.US, "%.2f", finalPayout)})"
    }

    private suspend fun observeShiptDeliveryLifecycle(
        snapshot: CapturedScreenSnapshot,
        shiptAdapter: com.example.dashwise.capture.ShiptAdapter,
        lower: String
    ): Boolean {
        val now = snapshot.capturedAt

        // Step 1: Shipt active delivery details screen showing the "Mark as delivered" slider
        if (shiptAdapter.isMarkAsDeliveredScreen(snapshot)) {
            val parsedScreen = shiptAdapter.parseOffer(snapshot, offerParser)
            val session = ensureActiveShiptSession(parsedScreen, now)
            if (session != null) {
                val updated = if (session.status != OfferStatus.DROPOFF_VERIFICATION) {
                    val transition = lifecycleEngine.transitionTo(session, OfferStatus.DROPOFF_VERIFICATION, now)
                    repository.updateOffer(transition.updatedOffer)
                    repository.recordLifecycleEvent(
                        session.id,
                        session.anonymousOrderId,
                        "SHIPT_DELIVERY_SLIDER_ARMED",
                        "Shipt Mark as delivered screen active (${session.merchantName})",
                        now
                    )
                    transition.updatedOffer
                } else {
                    session
                }
                val isNewArm = shiptArmedSessionId != updated.id || shiptArmedAtMs == 0L
                shiptArmedSessionId = updated.id
                shiptArmedMerchant = updated.merchantName
                shiptArmedPayout = shiptAdapter.extractCompletedOfferPayout(snapshot)
                    ?: parsedScreen.offeredPayout
                    ?: updated.effectivePayout
                if (isNewArm) {
                    shiptArmedAtMs = now
                }
                shiptLastSeenAtMs = now
            }
            return true
        }

        val armedId = shiptArmedSessionId
        val isArmed = armedId != null && (now - shiptLastSeenAtMs) <= SHIPT_ARMED_WINDOW_MS
        var activeShiptSession = repository.getActiveDeliverySession()?.takeIf { it.platform == DeliveryPlatform.SHIPT }
        if (shiptAdapter.isCompletionScreen(lower) && !isArmed && activeShiptSession == null) {
            activeShiptSession = promotePendingShiptPreviewToActive(now, snapshot.screenText)
        }

        // Direct Shipt completion confirmation screen ("Order delivered", "Marked as delivered", "Great job", "Pay earned", etc.)
        // Recognize even if the Mark-as-delivered screen wasn't armed first, so finishing a manually accepted Shipt order always adds its payout.
        if (shiptAdapter.isCompletionScreen(lower) && (isArmed || activeShiptSession != null)) {
            val extractedPay = shiptAdapter.extractCompletedOfferPayout(snapshot)
                ?: FINAL_EARNINGS_REGEX.find(snapshot.screenText)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                ?: shiptArmedPayout
                ?: activeShiptSession?.effectivePayout
            completeArmedOrActiveShiptDelivery(
                verifiedPayout = extractedPay,
                capturedAt = now,
                evidenceLabel = "Shipt order completion confirmed"
            )
            return true
        }

        if (!isArmed) return false

        // Step 2: Intermediate Shipt drop-off photo / confirmation screen after sliding Mark as delivered
        if (lower.contains("drop-off photo") || lower.contains("take photo") || lower.contains("send photo") || lower.contains("confirm delivery")) {
            shiptDropoffPhotoSeenAtMs = now
            return true
        }

        // Step 3B: Shipt transitioned cleanly off "Mark as delivered" to a hub screen ("My orders", "Available orders", "Open Metro")
        if (shiptAdapter.isPostDeliveryHubScreen(snapshot)) {
            val sliderOrPhotoCorroborated = shiptSliderMovedAtMs >= shiptArmedAtMs || shiptDropoffPhotoSeenAtMs >= shiptArmedAtMs
            val armedMerchantLower = shiptArmedMerchant?.lowercase(Locale.US)?.takeIf { it.length >= 3 }
            val orderNoLongerOnHub = armedMerchantLower == null || !lower.contains(armedMerchantLower)
            val elapsedSinceArmed = now - shiptArmedAtMs

            if (sliderOrPhotoCorroborated || (elapsedSinceArmed >= 1_200L && orderNoLongerOnHub)) {
                completeArmedOrActiveShiptDelivery(
                    verifiedPayout = shiptArmedPayout,
                    capturedAt = now,
                    evidenceLabel = "Shipt Mark as delivered slide exit verified"
                )
                return true
            }
        }
        return false
    }

    private suspend fun ensureActiveShiptSession(
        parsedScreen: com.example.dashwise.parser.ParsedOffer,
        now: Long
    ): OfferEntity? {
        val existingActive = repository.getActiveDeliverySession()
        if (existingActive != null && existingActive.platform == DeliveryPlatform.SHIPT) {
            val updatedPayout = parsedScreen.offeredPayout?.takeIf { it > 0.0 && existingActive.offeredPayout <= 0.0 }
            val updatedMerchant = parsedScreen.merchantName.takeIf { it != "Unknown Merchant" && existingActive.merchantName == "Unknown Merchant" }
            if (updatedPayout != null || updatedMerchant != null) {
                val fixed = existingActive.copy(
                    offeredPayout = updatedPayout ?: existingActive.offeredPayout,
                    merchantName = updatedMerchant ?: existingActive.merchantName
                )
                repository.updateOffer(fixed)
                return fixed
            }
            return existingActive
        }

        // Promote an in-memory Shipt preview (rated when the driver opened the detail card) ONCE when claimed
        promotePendingShiptPreviewToActive(now, null, parsedScreen)?.let { return it }

        // Attach a recently captured Shipt offer if driver claimed it directly in Shipt
        val recentShipt = repository.getAllOffersSnapshot().firstOrNull {
            it.platform == DeliveryPlatform.SHIPT &&
                !it.status.isCompletedOrReconciled() &&
                it.status != OfferStatus.DECLINED &&
                it.status != OfferStatus.CANCELED &&
                (now - it.createdAt) <= 3 * 3_600_000L
        }
        if (recentShipt != null) {
            val activated = recentShipt.copy(
                status = OfferStatus.ACCEPTED,
                merchantName = if (parsedScreen.merchantName != "Unknown Merchant") parsedScreen.merchantName else recentShipt.merchantName,
                offeredPayout = parsedScreen.offeredPayout ?: recentShipt.offeredPayout
            )
            repository.updateOffer(activated)
            if (repository.getStopsForSession(activated.id).isEmpty()) {
                val stops = stackedManager.createInitialStopsForSession(
                    parent = activated,
                    stopMerchants = listOf(activated.merchantName),
                    customerLabels = listOf("Customer 1"),
                    isMixedShoppingAndRestaurant = false
                )
                repository.upsertStops(stops)
            }
            return activated
        }

        // Otherwise create a tracked Shipt session from the active Mark-as-delivered screen so completion is never lost
        val payout = parsedScreen.offeredPayout ?: return null
        val miles = parsedScreen.listedMileage ?: 2.0
        val rated = ratingEngine.evaluate(
            SmartRatingInput(
                offeredPayout = payout,
                listedMileage = miles,
                estimatedMinutes = parsedScreen.estimatedMinutes,
                isShopping = true,
                shoppingItemCount = parsedScreen.shoppingItemCount,
                shoppingUnitCount = parsedScreen.shoppingUnitCount
            )
        )
        val offerId = "offer_${UUID.randomUUID().toString().take(10)}"
        val anonId = "ORD-${offerId.takeLast(4).uppercase()}"
        val created = OfferEntity(
            id = offerId,
            anonymousOrderId = anonId,
            fingerprint = parsedScreen.fingerprint,
            platform = DeliveryPlatform.SHIPT,
            merchantName = parsedScreen.merchantName,
            merchantLocationId = parsedScreen.merchantLocationId,
            offeredPayout = payout,
            listedMileage = miles,
            estimatedMinutes = parsedScreen.estimatedMinutes,
            pickupCount = 1,
            dropoffCount = 1,
            isShopping = true,
            shoppingItemCount = parsedScreen.shoppingItemCount,
            shoppingUnitCount = parsedScreen.shoppingUnitCount,
            smartRating = rated.score,
            ratingCategory = rated.category,
            dollarsPerMile = rated.dollarsPerMile,
            estimatedHourly = rated.estimatedHourly,
            estimatedExpense = rated.estimatedExpense,
            estimatedProfit = rated.estimatedProfit,
            status = OfferStatus.ACCEPTED,
            workflowType = com.example.dashwise.model.DeliveryWorkflowType.SHOPPING_CHECKOUT,
            isSimulated = false,
            createdAt = now
        )
        repository.upsertOffer(created)
        val stops = stackedManager.createInitialStopsForSession(
            parent = created,
            stopMerchants = listOf(created.merchantName),
            customerLabels = listOf("Customer 1"),
            isMixedShoppingAndRestaurant = false
        )
        repository.upsertStops(stops)
        repository.recordLifecycleEvent(offerId, anonId, "ACCEPTED", "Shipt active delivery attached from Mark as delivered screen", now)
        return created
    }

    private suspend fun completeArmedOrActiveShiptDelivery(
        verifiedPayout: Double?,
        capturedAt: Long,
        evidenceLabel: String
    ) {
        val armedId = shiptArmedSessionId
        val target = (if (armedId != null) repository.getOfferById(armedId) else null)
            ?: repository.getActiveDeliverySession()?.takeIf { it.platform == DeliveryPlatform.SHIPT }
            ?: return

        if (target.status.isCompletedOrReconciled()) {
            clearShiptArmedState()
            return
        }

        completeNextStopForSession(
            active = target,
            verifiedPayout = verifiedPayout,
            capturedAt = capturedAt,
            evidenceKind = CompletionEvidenceKind.HANDOFF_CONFIRMED
        )
        repository.recordLifecycleEvent(target.id, target.anonymousOrderId, "SHIPT_DELIVERED", evidenceLabel, capturedAt)
        val completedPay = verifiedPayout?.takeIf { it > 0.0 } ?: target.effectivePayout
        _statusEvent.value = if (completedPay > 0.0) {
            String.format(Locale.US, "Shipt order completed (%s • $%.2f)", target.merchantName, completedPay)
        } else {
            "Shipt order completed (${target.merchantName})"
        }
        clearShiptArmedState()
    }

    private suspend fun promotePendingShiptPreviewToActive(
        now: Long,
        rawScreenText: String? = null,
        parsedScreen: com.example.dashwise.parser.ParsedOffer? = null
    ): OfferEntity? {
        val preview = pendingShiptPreviewOffer ?: return null
        if ((now - pendingShiptPreviewAtMs) > SHIPT_PREVIEW_CLAIM_WINDOW_MS) {
            pendingShiptPreviewOffer = null
            pendingShiptPreviewAtMs = 0L
            return null
        }

        // Duplicate guardrail: never insert the claimed Shipt order if it was already registered in Room
        val existing = repository.findRecentMatchingOffer(
            platform = DeliveryPlatform.SHIPT,
            fingerprint = preview.fingerprint,
            merchantName = preview.merchantName,
            offeredPayout = preview.offeredPayout,
            listedMileage = preview.listedMileage,
            dropoffCount = preview.dropoffCount,
            isAddOn = false,
            windowMs = SHIPT_DUPLICATE_OFFER_WINDOW_MS,
            now = now
        )
        pendingShiptPreviewOffer = null
        pendingShiptPreviewAtMs = 0L
        if (existing != null) {
            return existing
        }

        val screenMerchant = parsedScreen?.merchantName?.takeIf { it != "Unknown Merchant" }
            ?: rawScreenText?.let { offerParser.parse(it, DeliveryPlatform.SHIPT).merchantName }
                ?.takeIf { !OfferParser.isUiChromeLabel(it) && !OfferParser.isCustomerOrMenuItemLabel(it) }
        val resolvedMerchant = if (preview.merchantName == "Unknown Merchant" && screenMerchant != null) {
            screenMerchant
        } else {
            preview.merchantName
        }
        val accepted = preview.copy(
            merchantName = resolvedMerchant,
            offeredPayout = parsedScreen?.offeredPayout?.takeIf { it > 0.0 } ?: preview.offeredPayout,
            status = OfferStatus.ACCEPTED,
            outcomeVerifiedAt = now,
            createdAt = now
        )
        recentlyRegisteredOfferKeys["${DeliveryPlatform.SHIPT.name}|${accepted.fingerprint}"] = now
        repository.upsertOffer(accepted)
        if (repository.getStopsForSession(accepted.id).isEmpty()) {
            val stops = stackedManager.createInitialStopsForSession(
                parent = accepted,
                stopMerchants = listOf(accepted.merchantName),
                customerLabels = listOf("Customer 1"),
                isMixedShoppingAndRestaurant = false
            )
            repository.upsertStops(stops)
        }
        repository.recordLifecycleEvent(
            accepted.id,
            accepted.anonymousOrderId,
            "ACCEPTED",
            "Shipt order claimed manually (${accepted.merchantName})",
            now
        )
        return accepted
    }

    private fun clearShiptArmedState() {
        shiptArmedSessionId = null
        shiptArmedMerchant = null
        shiptArmedPayout = null
        shiptArmedAtMs = 0L
        shiptLastSeenAtMs = 0L
        shiptSliderMovedAtMs = 0L
        shiptDropoffPhotoSeenAtMs = 0L
    }

    private suspend fun completeNextStopForSession(
        active: OfferEntity,
        verifiedPayout: Double?,
        capturedAt: Long,
        evidenceKind: CompletionEvidenceKind
    ) {
        var stops = repository.getStopsForSession(active.id)
        if (stops.isEmpty()) {
            stops = stackedManager.createInitialStopsForSession(
                parent = active,
                stopMerchants = listOf(active.merchantName),
                customerLabels = (1..active.dropoffCount.coerceAtLeast(1)).map { "Customer $it" },
                isMixedShoppingAndRestaurant = active.isMixedStack
            )
            repository.upsertStops(stops)
        }
        val nextStop = stops.firstOrNull { !it.status.isTerminal() } ?: return
        val update = stackedManager.markStopDelivered(
            parent = active,
            stops = stops,
            stopId = nextStop.id,
            evidence = CompletionEvidence(
                kind = evidenceKind,
                corroboratedByPlatformCompletion = true,
                evidenceKey = "live_${active.id}_${nextStop.stopIndex}_${capturedAt / 5000}"
            )
        )
        repository.upsertStops(update.updatedStops)
        var finalParent = update.updatedParent
        verifiedPayout?.takeIf { it > 0.0 }?.let { verifiedPay ->
            if (update.progress.parentShouldComplete) {
                finalParent = earningsEngine.reconcileFinalPayout(finalParent, verifiedPay, capturedAt)
            }
        }
        repository.updateOffer(finalParent)
        repository.recordLifecycleEvent(active.id, active.anonymousOrderId, update.eventType, update.details, capturedAt)

        if (update.progress.parentShouldComplete) {
            if (active.isStacked || update.updatedStops.size > 1) {
                performanceMonitor.increment(DiagnosticCounter.STACKED_COMPLETION_SUCCESS)
            } else {
                performanceMonitor.increment(DiagnosticCounter.SINGLE_COMPLETION_SUCCESS)
            }
            val currentSettings = settingsStore.settingsFlow.first()
            if (currentSettings.daiObservationEnabled) {
                daiEngine.buildObservationFromCompletedOffer(finalParent)?.let { obs ->
                    repository.recordMerchantObservation(obs)
                }
            }
            maybeTriggerAutoResumeAfterCompletion(finalParent.id, finalParent.platform)
            multiAppReminderManager?.onDeliveryFinished(finalParent.id, canceled = false)
        }
    }

    private suspend fun reconcileAdditionalTipFromNotification(
        platform: DeliveryPlatform,
        tipAmount: Double,
        notificationKey: String
    ) {
        val recentCompleted = repository.getAllOffersSnapshot()
            .firstOrNull { it.platform == platform && it.status.isCompletedOrReconciled() && !(it.isAddOn && it.parentSessionId != null) }
            ?: return
        val res = earningsEngine.applyAdditionalTip(recentCompleted, tipAmount, "notif_$notificationKey")
        if (res.applied) {
            repository.updateOffer(res.updatedOffer)
            performanceMonitor.increment(DiagnosticCounter.TIP_RECONCILIATION)
            repository.recordLifecycleEvent(
                recentCompleted.id,
                recentCompleted.anonymousOrderId,
                "TIP_RECONCILED",
                "Notification additional tip +$${String.format(Locale.US, "%.2f", tipAmount)}"
            )
            _statusEvent.value = "Reconciled +$${String.format(Locale.US, "%.2f", tipAmount)} additional tip"
        }
    }

    private fun readSystemPermissionStatus(
        accessibilityConnected: Boolean = false,
        notificationListenerConnected: Boolean = false,
        activePlatform: DeliveryPlatform? = null
    ): LiveServiceStatus {
        val overlayOk = runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryOk = runCatching { pm?.isIgnoringBatteryOptimizations(context.packageName) == true }.getOrDefault(false)
        val captureCapable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && accessibilityConnected
        return LiveServiceStatus(
            accessibilityConnected = accessibilityConnected,
            notificationListenerConnected = notificationListenerConnected,
            overlayPermissionGranted = overlayOk,
            batteryUnrestricted = batteryOk,
            screenCaptureCapable = captureCapable,
            activePlatform = activePlatform
        )
    }
}
