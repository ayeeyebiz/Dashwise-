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
    private val floatingOverlay: FloatingOfferOverlayManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val screenProcessMutex = Mutex()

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

    private var activeAutomationJob: Job? = null

    companion object {
        private const val ADAPTIVE_OCR_COOLDOWN_MS = 1_200L
        private val TIP_AMOUNT_REGEX = Regex("""\$\s*(\d{1,3}(?:\.\d{1,2})?)""")
        private val FINAL_EARNINGS_REGEX = Regex("""(?:you earned|total earned|this delivery|dash total|final payout)\D*\$\s*(\d{1,3}\.\d{2})""", RegexOption.IGNORE_CASE)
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
        _serviceStatus.value = _serviceStatus.value.copy(activePlatform = null)
        hideAllOverlays()
    }

    fun clearStatusEvent() {
        _statusEvent.value = null
    }

    fun hideAllOverlays() {
        _liveOverlay.value?.let { automationMachine.cancelPendingDecision(it.offer.id) }
        activeAutomationJob?.cancel()
        _liveOverlay.value = null
        floatingOverlay.hide()
    }

    /**
     * Triggered by DashWiseNotificationListenerService when DoorDash / Uber Eats / Shipt posts a notification.
     */
    fun onPlatformNotificationReceived(
        platform: DeliveryPlatform,
        notificationKey: String,
        title: String,
        text: String
    ) {
        scope.launch {
            val combined = "$title\n$text"
            val lower = combined.lowercase(Locale.US)

            // 1. Check for post-delivery additional tip notification
            if (lower.contains("tip") && (lower.contains("added") || lower.contains("extra") || lower.contains("additional"))) {
                val match = TIP_AMOUNT_REGEX.find(combined)
                val tipAmount = match?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                if (tipAmount != null && tipAmount > 0.0) {
                    reconcileAdditionalTipFromNotification(platform, tipAmount, notificationKey)
                    return@launch
                }
            }

            // 2. Wake accessibility reader for incoming offer notification
            if (lower.contains("new order") || lower.contains("delivery") || lower.contains("offer") || lower.contains("$")) {
                performanceMonitor.increment(DiagnosticCounter.UNIQUE_SIGNAL)
                val access = hardwareAccess
                if (access != null) {
                    val snapshot = access.readCurrentSnapshot()
                    if (snapshot.isReadableForeground && !snapshot.isBlankOrError) {
                        onLiveScreenSnapshot(snapshot)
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
            if (!screenProcessMutex.tryLock()) return@launch
            try {
                val adapter = platformRegistry.resolveByPackage(snapshot.packageName)
                if (adapter == null || !snapshot.isReadableForeground || snapshot.isBlankOrError) {
                    return@launch
                }

                _serviceStatus.value = _serviceStatus.value.copy(activePlatform = adapter.platform)

                val currentSettings = settingsStore.settingsFlow.first()
                if (currentSettings.isPaused) {
                    hideAllOverlays()
                    return@launch
                }

                // A. Check if this is an incoming offer screen
                if (adapter.isOfferScreen(snapshot)) {
                    processIncomingLiveOffer(snapshot, adapter.platform, currentSettings)
                    return@launch
                }

                // B. If an overlay was visible for a previous offer, hide it now that offer screen exited
                if (_liveOverlay.value != null && !adapter.isDeclineConfirmationDialog(snapshot)) {
                    hideAllOverlays()
                }

                // C. Observe live delivery lifecycle progression when enabled
                if (currentSettings.deliveryCompletionTracking) {
                    observeLiveDeliveryLifecycle(snapshot)
                }
            } finally {
                screenProcessMutex.unlock()
            }
        }
    }

    private suspend fun processIncomingLiveOffer(
        snapshot: CapturedScreenSnapshot,
        platform: DeliveryPlatform,
        currentSettings: DashWiseSettings
    ) {
        val adapter = platformRegistry.resolveByPlatform(platform)
        val parseStart = System.currentTimeMillis()
        var parsed = adapter.parseOffer(snapshot, offerParser)
        performanceMonitor.recordLatency(LatencyStage.PARSING, (System.currentTimeMillis() - parseStart).coerceAtLeast(1L))

        // OCR Fallback: ONLY run on-device ML Kit OCR when accessibility text is missing payout/mileage
        // AND strictly inside the authorized platform foreground with adaptive cooldown!
        if (!parsed.isEconomicsValid) {
            val now = System.currentTimeMillis()
            val access = hardwareAccess
            if (access != null && (now - lastOcrCaptureMs) >= ADAPTIVE_OCR_COOLDOWN_MS) {
                lastOcrCaptureMs = now
                val shotStart = System.currentTimeMillis()
                val bitmap = access.captureAuthorizedScreenshot(snapshot.packageName)
                if (bitmap != null) {
                    performanceMonitor.recordLatency(LatencyStage.SCREENSHOT, (System.currentTimeMillis() - shotStart).coerceAtLeast(1L))
                    try {
                        when (val ocrRes = ocrEngine.recognizeBitmap(bitmap)) {
                            is OcrResult.Success -> {
                                performanceMonitor.recordLatency(LatencyStage.OCR, ocrRes.latencyMs)
                                val mergedText = "${snapshot.screenText}\n${ocrRes.text}"
                                parsed = offerParser.parse(
                                    rawText = mergedText,
                                    platformHint = platform,
                                    explicitAddOnHint = adapter.isAddOnScreen(snapshot)
                                )
                            }
                            is OcrResult.TimedOut -> {
                                performanceMonitor.increment(DiagnosticCounter.SERVICE_ERROR)
                            }
                            is OcrResult.Failure -> {
                                performanceMonitor.increment(DiagnosticCounter.SERVICE_ERROR)
                            }
                        }
                    } finally {
                        if (!bitmap.isRecycled) bitmap.recycle()
                    }
                }
            }
        }

        // Prevent duplicate processing/overlays for repeated readings of the same live offer
        if (parsed.fingerprint == lastProcessedOfferFingerprint && _liveOverlay.value?.offer?.fingerprint == parsed.fingerprint) {
            return
        }

        val recentDup = repository.findRecentDuplicateOffer(parsed.fingerprint, windowMs = 20_000L)
        if (recentDup != null && _liveOverlay.value?.offer?.fingerprint == parsed.fingerprint) {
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

        val profile = repository.getSelectedProfileOrDefault()
        val activeSession = repository.getActiveDeliverySession()
        val observations = repository.getAllMerchantObservations()
        val now = System.currentTimeMillis()
        val (daiDelta, _) = daiEngine.computeAdaptiveDurationDeltaMinutes(parsed.merchantLocationId, observations, now)
        val canApplyDai = currentSettings.daiAdaptiveRatingEnabled &&
            observations.size >= AdaptiveIntelligenceEngine.MIN_TOTAL_OBSERVATIONS_FOR_ADAPTIVE_MODE

        val isAddOnContext = parsed.isAddOn && activeSession != null && currentSettings.addOnRecognition
        var projectedCombinedSummary: String? = null

        val rating = if (parsed.isEconomicsValid) {
            if (isAddOnContext) {
                val addOnEval = addonManager.evaluateIncrementalAddOn(
                    activeParent = activeSession!!,
                    parsedAddOn = parsed,
                    profile = profile,
                    applyAdaptiveDelta = canApplyDai,
                    daiDeltaMinutes = daiDelta
                )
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
                        daiAdjustedMinutesDelta = daiDelta
                    ),
                    profile = profile,
                    applyAdaptiveDelta = canApplyDai
                )
            }
        } else {
            SmartRatingResult(
                score = 0, category = RatingCategory.VERY_POOR,
                dollarsPerMile = 0.0, estimatedHourly = 0.0,
                effectiveMileage = parsed.listedMileage ?: 0.0,
                effectiveMinutes = parsed.estimatedMinutes.toDouble(),
                estimatedExpense = 0.0, estimatedProfit = 0.0,
                hourlySubScore = 0, dollarsPerMileSubScore = 0,
                distanceSubScore = 0, payoutSubScore = 0, complexitySubScore = 0,
                appliedDaiDeltaMinutes = 0.0
            )
        }

        val ruleEval = ruleEvaluator.evaluate(
            parsed = parsed,
            rating = rating,
            profile = profile,
            effectiveMode = currentSettings.effectiveAutomationMode
        )

        val commitStart = System.currentTimeMillis()
        val offerId = "offer_${UUID.randomUUID().toString().take(10)}"
        val anonId = "ORD-${offerId.takeLast(4).uppercase()}"
        val offerEntity = OfferEntity(
            id = offerId,
            anonymousOrderId = anonId,
            fingerprint = parsed.fingerprint,
            platform = platform,
            merchantName = parsed.merchantName,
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
            status = if (parsed.isEconomicsValid) OfferStatus.OFFER_VERIFIED else OfferStatus.NEEDS_REVIEW,
            workflowType = parsed.workflowType,
            requirementsCsv = parsed.requirements.joinToString(",") { it.name },
            potentialAdditionalTip = parsed.potentialAdditionalTip,
            isSimulated = false,
            createdAt = now
        )
        repository.upsertOffer(offerEntity)
        repository.recordLifecycleEvent(offerId, anonId, "NEW", "Live offer captured (${platform.displayName})", now)

        if (parsed.isEconomicsValid) {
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
            isCheckingHold = !parsed.isEconomicsValid,
            holdReason = parsed.payoutHoldReason ?: parsed.mileageHoldReason,
            isPendingAutomation = parsed.isEconomicsValid && (
                ruleEval.recommendedAction == AutomationDecisionAction.AUTO_ACCEPT ||
                    ruleEval.recommendedAction == AutomationDecisionAction.AUTO_DECLINE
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
            onDismiss = { hideAllOverlays() }
        )
        performanceMonitor.increment(DiagnosticCounter.OVERLAY_SHOWN)
        repository.recordLifecycleEvent(offerId, anonId, "OVERLAY", "Live floating overlay displayed", now + 2)
        performanceMonitor.recordLatency(LatencyStage.COMMIT, (System.currentTimeMillis() - commitStart).coerceAtLeast(1L))

        if (parsed.isEconomicsValid) {
            soundManager.playForOffer(parsed.fingerprint, rating.score, currentSettings)
        }

        if (overlayState.isPendingAutomation) {
            runLiveAutomationDecision(overlayState, currentSettings)
        }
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

            val result: AutomationExecutionResult = automationMachine.executeDecision(
                offerId = overlay.offer.id,
                expectedFingerprint = overlay.offer.fingerprint,
                action = overlay.pendingAction,
                adapter = adapter,
                bridge = access,
                requireDeclineConfirmation = currentSettings.autoDeclineConfirmation,
                requireAcceptanceVerification = currentSettings.autoAcceptanceVerification,
                extractFingerprint = { snap ->
                    if (adapter.isOfferScreen(snap)) adapter.parseOffer(snap, offerParser).fingerprint else null
                }
            )
            handleAutomationOutcome(overlay, result)
        }
    }

    fun dispatchManualOverlayAction(overlay: LiveOfferOverlayState, accept: Boolean) {
        automationMachine.cancelPendingDecision(overlay.offer.id)
        activeAutomationJob?.cancel()
        scope.launch {
            val access = hardwareAccess
            val currentSettings = settingsStore.settingsFlow.first()
            if (access != null && !overlay.offer.isSimulated) {
                val adapter = platformRegistry.resolveByPlatform(overlay.offer.platform)
                val immediateMachine = AutomationStateMachine(
                    cancellationIntervalMs = 0L,
                    declineVerificationIntervalMs = 1_600L
                )
                val res = immediateMachine.executeDecision(
                    offerId = overlay.offer.id,
                    expectedFingerprint = overlay.offer.fingerprint,
                    action = if (accept) AutomationDecisionAction.AUTO_ACCEPT else AutomationDecisionAction.AUTO_DECLINE,
                    adapter = adapter,
                    bridge = access,
                    requireDeclineConfirmation = currentSettings.autoDeclineConfirmation,
                    requireAcceptanceVerification = currentSettings.autoAcceptanceVerification,
                    extractFingerprint = { snap ->
                        if (adapter.isOfferScreen(snap)) adapter.parseOffer(snap, offerParser).fingerprint else null
                    }
                )
                handleAutomationOutcome(overlay, res)
            } else {
                val now = System.currentTimeMillis()
                if (accept) {
                    commitAcceptedOffer(overlay, now, now, now)
                } else {
                    commitDeclinedOffer(overlay, now, now, null, now)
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

    private suspend fun handleAutomationOutcome(
        overlay: LiveOfferOverlayState,
        result: AutomationExecutionResult
    ) {
        result.timelineEvents.forEach { (type, details) ->
            repository.recordLifecycleEvent(overlay.offer.id, overlay.offer.anonymousOrderId, type, details)
        }
        if (result.dispatchCount > 0) {
            performanceMonitor.increment(DiagnosticCounter.NATIVE_DISPATCH, result.dispatchCount)
        }

        when (result.finalState) {
            AutomationState.VERIFIED_ACCEPTED -> {
                performanceMonitor.increment(DiagnosticCounter.VERIFIED_ACCEPT)
                commitAcceptedOffer(
                    overlay = overlay,
                    decisionRequestedAt = result.decisionRequestedAt,
                    tapAt = result.nativeTapDispatchedAt,
                    verifiedAt = result.outcomeVerifiedAt
                )
            }
            AutomationState.VERIFIED_DECLINED -> {
                performanceMonitor.increment(DiagnosticCounter.VERIFIED_DECLINE)
                commitDeclinedOffer(
                    overlay = overlay,
                    decisionRequestedAt = result.decisionRequestedAt,
                    tapAt = result.nativeTapDispatchedAt,
                    confirmAt = result.confirmationDispatchedAt,
                    verifiedAt = result.outcomeVerifiedAt
                )
            }
            AutomationState.CANCELLED_BY_USER -> {
                _statusEvent.value = "Automated decision cancelled by driver"
            }
            else -> {
                performanceMonitor.increment(DiagnosticCounter.PRE_TAP_TIMEOUT)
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
                _statusEvent.value = result.reason
            }
        }
    }

    private suspend fun commitAcceptedOffer(
        overlay: LiveOfferOverlayState,
        decisionRequestedAt: Long,
        tapAt: Long?,
        verifiedAt: Long?
    ) {
        val now = verifiedAt ?: System.currentTimeMillis()
        val activeSession = repository.getActiveDeliverySession()
        val profile = repository.getSelectedProfileOrDefault()

        if (overlay.offer.isAddOn && activeSession != null && activeSession.id != overlay.offer.id) {
            val existingStops = repository.getStopsForSession(activeSession.id)
            val result = addonManager.acceptAddOn(
                activeParent = activeSession,
                existingStops = existingStops,
                addOnOffer = overlay.offer.copy(
                    decisionRequestedAt = decisionRequestedAt,
                    nativeTapDispatchedAt = tapAt,
                    outcomeVerifiedAt = now
                ),
                profile = profile,
                now = now
            )
            repository.updateOffer(result.updatedParentSession)
            repository.updateOffer(result.linkedAddOnRecord)
            repository.upsertStops(result.newChildStops)
            repository.recordLifecycleEvent(
                activeSession.id,
                activeSession.anonymousOrderId,
                "ADDON_LINKED",
                "Live add-on linked (+$${"%.2f".format(overlay.offer.offeredPayout)})",
                now
            )
        } else {
            val accepted = overlay.offer.copy(
                status = OfferStatus.ACCEPTED,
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
            repository.recordLifecycleEvent(accepted.id, accepted.anonymousOrderId, "ACCEPTED", "Live offer accepted", now)
        }
        hideAllOverlays()
    }

    private suspend fun commitDeclinedOffer(
        overlay: LiveOfferOverlayState,
        decisionRequestedAt: Long,
        tapAt: Long?,
        confirmAt: Long?,
        verifiedAt: Long?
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
        repository.recordLifecycleEvent(declined.id, declined.anonymousOrderId, "DECLINED", "Live offer declined", now)
        hideAllOverlays()
    }

    /**
     * Observes live DoorDash delivery screens for arrival stopwatch, pickup verification,
     * dropoff completion corroboration, and final earnings summaries without bypassing any verification.
     */
    private suspend fun observeLiveDeliveryLifecycle(snapshot: CapturedScreenSnapshot) {
        val active = repository.getActiveDeliverySession() ?: return
        val lower = snapshot.screenText.lowercase(Locale.US)
        val sig = "${active.id}|${lower.take(120).hashCode()}"
        if (sig == lastLifecycleSignature) return

        // 1. Arrived at merchant -> start waiting stopwatch
        if (active.arrivedAtMerchantAt == null &&
            (lower.contains("waiting for order") || lower.contains("confirm pickup") || lower.contains("pick up order") || lower.contains("start shopping"))
        ) {
            lastLifecycleSignature = sig
            val res = lifecycleEngine.transitionTo(active, OfferStatus.ARRIVED_AT_MERCHANT)
            repository.updateOffer(res.updatedOffer)
            repository.recordLifecycleEvent(active.id, active.anonymousOrderId, res.eventType, res.details)
            return
        }

        // 2. Verified pickup -> stop waiting stopwatch
        if (active.pickedUpAt == null &&
            (lower.contains("deliver to") || lower.contains("head to customer") || lower.contains("drop-off instructions") || lower.contains("complete delivery steps"))
        ) {
            lastLifecycleSignature = sig
            val res = lifecycleEngine.transitionTo(active, OfferStatus.PICKUP_COMPLETED)
            repository.updateOffer(res.updatedOffer)
            repository.recordLifecycleEvent(active.id, active.anonymousOrderId, res.eventType, res.details)
            return
        }

        // 3. Positive earnings summary / delivery completed screen corroboration
        val earningsMatch = FINAL_EARNINGS_REGEX.find(snapshot.screenText)
        val hasCompletionEvidence = earningsMatch != null ||
            lower.contains("delivery complete") ||
            lower.contains("order completed") ||
            lower.contains("you earned")

        if (hasCompletionEvidence && !lower.contains("receipt") && !lower.contains("take photo of receipt")) {
            lastLifecycleSignature = sig
            val stops = repository.getStopsForSession(active.id)
            val nextStop = stops.firstOrNull { !it.status.isTerminal() }
            if (nextStop != null) {
                val update = stackedManager.markStopDelivered(
                    parent = active,
                    stops = stops,
                    stopId = nextStop.id,
                    evidence = CompletionEvidence(
                        kind = CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED,
                        corroboratedByPlatformCompletion = true,
                        evidenceKey = "live_${active.id}_${nextStop.stopIndex}_${snapshot.capturedAt / 5000}"
                    )
                )
                repository.upsertStops(update.updatedStops)
                var finalParent = update.updatedParent
                earningsMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { verifiedPay ->
                    if (update.progress.parentShouldComplete) {
                        finalParent = earningsEngine.reconcileFinalPayout(finalParent, verifiedPay)
                    }
                }
                repository.updateOffer(finalParent)
                repository.recordLifecycleEvent(active.id, active.anonymousOrderId, update.eventType, update.details)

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
                }
            }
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
