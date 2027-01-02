package com.example.dashwise.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.dashwise.AppContainer
import com.example.dashwise.data.DashWiseRepository
import com.example.dashwise.data.db.DeliveryStopEntity
import com.example.dashwise.data.db.DiagnosticSessionEntity
import com.example.dashwise.data.db.EarningsAdjustmentEntity
import com.example.dashwise.data.db.LifecycleEventEntity
import com.example.dashwise.data.db.MerchantObservationEntity
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.diagnostics.DiagnosticCounter
import com.example.dashwise.diagnostics.LatencyStage
import com.example.dashwise.earnings.EarningsSummaryReport
import com.example.dashwise.intelligence.DaiInsightsSnapshot
import com.example.dashwise.lifecycle.CompletionEvidence
import com.example.dashwise.lifecycle.CompletionEvidenceKind
import com.example.dashwise.model.AutomationDecisionAction
import com.example.dashwise.model.AutomationMode
import com.example.dashwise.model.DashWiseSettings
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.HistorySortOption
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.RatingCategory
import com.example.dashwise.model.ReportDateRange
import com.example.dashwise.model.StopStatus
import com.example.dashwise.ocr.OcrResult
import com.example.dashwise.parser.ParsedOffer
import com.example.dashwise.rating.SmartRatingInput
import com.example.dashwise.rating.SmartRatingResult
import com.example.dashwise.rules.RuleEvaluationResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

data class LiveOfferOverlayState(
    val offer: OfferEntity,
    val parsed: ParsedOffer,
    val rating: SmartRatingResult,
    val ruleEvaluation: RuleEvaluationResult,
    val isCheckingHold: Boolean = false,
    val holdReason: String? = null,
    val isPendingAutomation: Boolean = false,
    val pendingAction: AutomationDecisionAction = AutomationDecisionAction.NONE,
    val projectedCombinedSummary: String? = null
)

data class HistoryFilterState(
    val query: String = "",
    val platform: DeliveryPlatform? = null,
    val statusFilter: String = "ALL", // ALL, ACCEPTED, DECLINED, COMPLETED, SHOPPING, DELIVERY, STACKED, ADDON, NEEDS_REVIEW
    val sortOption: HistorySortOption = HistorySortOption.MOST_RECENT
)

class DashWiseViewModel(
    private val container: AppContainer
) : ViewModel() {

    private val repository = container.repository
    private val settingsStore = container.settingsDataStore
    private val ocrEngine = container.ocrEngine
    private val offerParser = container.offerParser
    private val platformRegistry = container.platformRegistry
    private val ratingEngine = container.ratingEngine
    private val ruleEvaluator = container.ruleEvaluator
    private val automationMachine = container.automationStateMachine
    private val lifecycleEngine = container.lifecycleEngine
    private val stackedManager = container.stackedOrderManager
    private val addonManager = container.addonOrderManager
    private val earningsEngine = container.earningsEngine
    private val performanceMonitor = container.performanceMonitor
    private val daiEngine = container.adaptiveIntelligence
    private val soundManager = container.soundAlertManager
    private val liveCoordinator = container.liveCoordinator
    private val backupManager = container.backupManager
    private val multiAppReminderManager = container.multiAppReminderManager

    val liveServiceStatus = liveCoordinator.serviceStatus
    val backupStatus = backupManager.backupStatus

    val settings: StateFlow<DashWiseSettings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DashWiseSettings())

    val allOffers: StateFlow<List<OfferEntity>> = repository.allOffers
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val visibleHistoryOffers: StateFlow<List<OfferEntity>> = repository.visibleHistoryOffers
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeDeliverySession: StateFlow<OfferEntity?> = repository.activeDeliverySession
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val allStops: StateFlow<List<DeliveryStopEntity>> = repository.allStops
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeSessionStops: StateFlow<List<DeliveryStopEntity>> =
        combine(activeDeliverySession, allStops) { session, stops ->
            if (session == null) emptyList()
            else stops.filter { it.sessionId == session.id }.sortedBy { it.stopIndex }
        }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val profilePersistMutex = Mutex()
    private val pendingProfileMutations = AtomicInteger(0)

    private val _profilesState = MutableStateFlow<List<RuleProfileEntity>>(
        DashWiseRepository.defaultProfiles()
    )
    val allProfiles: StateFlow<List<RuleProfileEntity>> = _profilesState.asStateFlow()

    val selectedProfile: StateFlow<RuleProfileEntity> = _profilesState
        .map { profiles ->
            profiles.firstOrNull { it.isSelected }
                ?: profiles.firstOrNull()
                ?: DashWiseRepository.defaultProfiles().first()
        }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            DashWiseRepository.defaultProfiles().first()
        )

    val allAdjustments: StateFlow<List<EarningsAdjustmentEntity>> = repository.allAdjustments
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val recentLifecycleEvents: StateFlow<List<LifecycleEventEntity>> = repository.recentLifecycleEvents
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val diagnosticSessions: StateFlow<List<DiagnosticSessionEntity>> = repository.allDiagnosticSessions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeDiagnosticSession: StateFlow<DiagnosticSessionEntity?> = repository.activeDiagnosticSession
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val merchantObservations: StateFlow<List<MerchantObservationEntity>> = repository.allMerchantObservations
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val daiInsights: StateFlow<DaiInsightsSnapshot> = combine(
        merchantObservations,
        settings
    ) { observations, currentSettings ->
        daiEngine.analyze(
            observations = observations,
            predictiveEnabled = currentSettings.daiPredictiveInsightsEnabled
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            daiEngine.analyze(emptyList())
        )

    private val _liveOverlay = MutableStateFlow<LiveOfferOverlayState?>(null)
    val liveOverlay: StateFlow<LiveOfferOverlayState?> = _liveOverlay.asStateFlow()

    private val _statusBannerMessage = MutableStateFlow<String?>(null)
    val statusBannerMessage: StateFlow<String?> = _statusBannerMessage.asStateFlow()

    private val _isScanningOcr = MutableStateFlow(false)
    val isScanningOcr: StateFlow<Boolean> = _isScanningOcr.asStateFlow()

    private val _historyFilter = MutableStateFlow(HistoryFilterState())
    val historyFilter: StateFlow<HistoryFilterState> = _historyFilter.asStateFlow()

    private val _selectedReportRange = MutableStateFlow(ReportDateRange.TODAY)
    val selectedReportRange: StateFlow<ReportDateRange> = _selectedReportRange.asStateFlow()

    private val _customDateRange = MutableStateFlow<Pair<Long, Long>?>(null)
    val customDateRange: StateFlow<Pair<Long, Long>?> = _customDateRange.asStateFlow()

    private val _currentDayKey = MutableStateFlow(earningsEngine.computeLocalDayKey())

    private val ledgerSnapshot: Flow<Triple<List<OfferEntity>, List<DeliveryStopEntity>, List<EarningsAdjustmentEntity>>> =
        combine(allOffers, allStops, allAdjustments) { offers, stops, adjustments ->
            Triple(offers, stops, adjustments)
        }

    val todaySummary: StateFlow<EarningsSummaryReport> = combine(
        ledgerSnapshot,
        selectedProfile,
        _currentDayKey
    ) { (offers, stops, adjustments), profile, _ ->
        val (start, end) = earningsEngine.computeDateBounds(ReportDateRange.TODAY)
        earningsEngine.calculateReport(
            allOffers = offers,
            allAdjustments = adjustments,
            startMillis = start,
            endMillis = end,
            vehicleExpensePerMile = profile.vehicleExpensePerMile,
            includeSimulated = false,
            gasPricePerGallon = profile.gasPricePerGallon,
            vehicleMpg = profile.vehicleMpg,
            returnTravelPercent = profile.returnTravelAdjustmentPercent,
            allStops = stops
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            earningsEngine.calculateReport(emptyList(), emptyList(), 0L, Long.MAX_VALUE)
        )

    val selectedPeriodReport: StateFlow<EarningsSummaryReport> = combine(
        ledgerSnapshot,
        selectedProfile,
        selectedReportRange,
        customDateRange,
        _currentDayKey
    ) { (offers, stops, adjustments), profile, range, custom, _ ->
        val (start, end) = earningsEngine.computeDateBounds(
            range = range,
            customStartMillis = custom?.first,
            customEndMillis = custom?.second
        )
        earningsEngine.calculateReport(
            allOffers = offers,
            allAdjustments = adjustments,
            startMillis = start,
            endMillis = end,
            vehicleExpensePerMile = profile.vehicleExpensePerMile,
            includeSimulated = false,
            gasPricePerGallon = profile.gasPricePerGallon,
            vehicleMpg = profile.vehicleMpg,
            returnTravelPercent = profile.returnTravelAdjustmentPercent,
            allStops = stops
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            earningsEngine.calculateReport(emptyList(), emptyList(), 0L, Long.MAX_VALUE)
        )

    val filteredHistoryOffers: StateFlow<List<OfferEntity>> = combine(
        visibleHistoryOffers,
        historyFilter
    ) { offers, filter ->
        val filtered = offers.filter { offer ->
            val matchesQuery = filter.query.isBlank() ||
                offer.merchantName.contains(filter.query, ignoreCase = true) ||
                offer.anonymousOrderId.contains(filter.query, ignoreCase = true) ||
                offer.notes.contains(filter.query, ignoreCase = true)
            val matchesPlatform = filter.platform == null || offer.platform == filter.platform
            val matchesTag = when (filter.statusFilter) {
                "ACCEPTED" -> offer.status == OfferStatus.ACCEPTED || offer.status.isActiveDelivery()
                "DECLINED" -> offer.status == OfferStatus.DECLINED
                "COMPLETED" -> offer.status.isCompletedOrReconciled()
                "SHOPPING" -> offer.isShopping
                "DELIVERY" -> !offer.isShopping
                "STACKED" -> offer.isStacked
                "ADDON" -> offer.isAddOn
                "NEEDS_REVIEW" -> offer.status == OfferStatus.NEEDS_REVIEW || offer.status == OfferStatus.OUTCOME_UNKNOWN
                else -> true
            }
            matchesQuery && matchesPlatform && matchesTag
        }
        when (filter.sortOption) {
            HistorySortOption.MOST_RECENT -> filtered.sortedByDescending { it.createdAt }
            HistorySortOption.HIGHEST_PAYOUT -> filtered.sortedByDescending { it.effectivePayout }
            HistorySortOption.HIGHEST_RATING -> filtered.sortedByDescending { it.smartRating }
            HistorySortOption.HIGHEST_HOURLY -> filtered.sortedByDescending { it.estimatedHourly }
            HistorySortOption.HIGHEST_PER_MILE -> filtered.sortedByDescending { it.dollarsPerMile }
        }
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch {
            repository.ensureDefaultProfilesSeeded()
            repository.purgeSimulatedOrders()
            reconcileAutomationModeAndSelectedProfile()
            val seeded = repository.getAllProfilesSnapshot()
            if (seeded.isNotEmpty() && pendingProfileMutations.get() == 0) {
                _profilesState.value = seeded
            }
        }
        viewModelScope.launch {
            repository.allProfiles.collect { dbProfiles ->
                if (dbProfiles.isNotEmpty() && pendingProfileMutations.get() == 0) {
                    _profilesState.value = dbProfiles
                }
            }
        }
        // Automatically mirror profiles, rules, settings, offers, adjustments & DAI to
        // Downloads/DashWise/dashwise_auto_backup.json whenever user data changes (debounced 2s).
        viewModelScope.launch {
            var autoBackupJob: kotlinx.coroutines.Job? = null
            combine(
                repository.allProfiles,
                repository.allOffers,
                repository.allAdjustments,
                repository.allMerchantObservations,
                settingsStore.settingsFlow
            ) { profiles, offers, adjustments, observations, currentSettings ->
                "${profiles.hashCode()}|${offers.size}:${offers.firstOrNull()?.updatedAtKey()}|${adjustments.size}|${observations.size}|${currentSettings.hashCode()}"
            }.collect {
                autoBackupJob?.cancel()
                autoBackupJob = viewModelScope.launch {
                    kotlinx.coroutines.delay(2_000L)
                    backupManager.autoBackupToDownloads(force = false)
                }
            }
        }
        // Automatic midnight day-rollover watcher so Today's Earnings & Deliveries reset immediately at 12:00 AM
        viewModelScope.launch {
            while (true) {
                val waitMs = earningsEngine.millisUntilNextLocalMidnight()
                kotlinx.coroutines.delay(waitMs)
                refreshDayBoundary()
            }
        }
    }

    private fun OfferEntity.updatedAtKey(): String =
        "$id:$status:$effectivePayout:$isHistoryCleared:${completedAt ?: 0L}"

    fun refreshDayBoundary() {
        _currentDayKey.value = earningsEngine.computeLocalDayKey()
    }

    fun clearBanner() {
        _statusBannerMessage.value = null
        liveCoordinator.clearStatusEvent()
    }

    fun refreshLiveServiceStatus() {
        refreshDayBoundary()
        viewModelScope.launch(Dispatchers.Default) {
            liveCoordinator.refreshPermissionStatus()
        }
    }

    fun observeEventsForOffer(offerId: String): Flow<List<LifecycleEventEntity>> =
        repository.observeEventsForOffer(offerId)

    fun observeStopsForSession(sessionId: String): Flow<List<DeliveryStopEntity>> =
        repository.observeStopsForSession(sessionId)

    fun observeLinkedAddOns(parentId: String): Flow<List<OfferEntity>> =
        repository.observeLinkedAddOns(parentId)

    fun ingestOfferFromUri(
        context: Context,
        uri: Uri,
        platformHint: DeliveryPlatform = DeliveryPlatform.DOORDASH
    ) {
        viewModelScope.launch {
            _isScanningOcr.value = true
            val decoded = withContext(Dispatchers.IO) {
                runCatching {
                    context.applicationContext.contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                }.getOrNull()
            }
            if (decoded == null) {
                _isScanningOcr.value = false
                _statusBannerMessage.value = "Could not read selected screenshot."
                return@launch
            }
            try {
                ingestOfferFromBitmapInternal(decoded, platformHint)
            } finally {
                if (!decoded.isRecycled) decoded.recycle()
                _isScanningOcr.value = false
            }
        }
    }

    fun ingestOfferFromBitmap(
        bitmap: Bitmap,
        platformHint: DeliveryPlatform = DeliveryPlatform.DOORDASH
    ) {
        viewModelScope.launch {
            _isScanningOcr.value = true
            try {
                ingestOfferFromBitmapInternal(bitmap, platformHint)
            } finally {
                _isScanningOcr.value = false
            }
        }
    }

    private suspend fun ingestOfferFromBitmapInternal(
        bitmap: Bitmap,
        platformHint: DeliveryPlatform
    ) {
        val bitmapStart = System.currentTimeMillis()
        performanceMonitor.increment(DiagnosticCounter.UNIQUE_SIGNAL)
        performanceMonitor.recordLatency(LatencyStage.BITMAP, (System.currentTimeMillis() - bitmapStart).coerceAtLeast(1L))
        when (val result = ocrEngine.recognizeBitmap(bitmap)) {
            is OcrResult.Success -> {
                performanceMonitor.recordLatency(LatencyStage.OCR, result.latencyMs)
                ingestOfferTextInternal(
                    rawText = result.text,
                    platformHint = platformHint,
                    explicitAddOn = false
                )
            }
            is OcrResult.TimedOut -> {
                performanceMonitor.increment(DiagnosticCounter.SERVICE_ERROR)
                performanceMonitor.increment(DiagnosticCounter.UNVERIFIED_SIGNAL)
                _statusBannerMessage.value = "OCR timed out after ${result.timeoutMs}ms and recovered safely."
            }
            is OcrResult.Failure -> {
                performanceMonitor.increment(DiagnosticCounter.SERVICE_ERROR)
                _statusBannerMessage.value = "OCR failed: ${result.reason}"
            }
        }
    }

    fun ingestOfferFromText(
        rawText: String,
        platformHint: DeliveryPlatform = DeliveryPlatform.DOORDASH,
        explicitAddOn: Boolean = false
    ) {
        viewModelScope.launch {
            performanceMonitor.increment(DiagnosticCounter.UNIQUE_SIGNAL)
            ingestOfferTextInternal(rawText, platformHint, explicitAddOn)
        }
    }

    private suspend fun ingestOfferTextInternal(
        rawText: String,
        platformHint: DeliveryPlatform,
        explicitAddOn: Boolean
    ) {
        val currentSettings = settingsStore.settingsFlow.first()
        val profile = repository.getSelectedProfileOrDefault()
        val activeSession = repository.getActiveDeliverySession()

        val parseStart = System.currentTimeMillis()
        val parsed = offerParser.parse(
            rawText = rawText,
            platformHint = platformHint,
            explicitAddOnHint = explicitAddOn || (activeSession != null && rawText.contains("+$"))
        )
        val parseLatency = (System.currentTimeMillis() - parseStart).coerceAtLeast(1L)
        performanceMonitor.recordLatency(LatencyStage.PARSING, parseLatency)

        if (parsed.recoveredOcrDecimal) {
            performanceMonitor.increment(DiagnosticCounter.RECOVERED_OCR)
        }
        if (parsed.missingFields.isNotEmpty()) {
            performanceMonitor.increment(DiagnosticCounter.MISSING_FIELD, parsed.missingFields.size)
        }
        if (parsed.payoutHoldReason != null) {
            performanceMonitor.increment(DiagnosticCounter.PAYOUT_HOLD)
        }
        if (parsed.mileageHoldReason != null) {
            performanceMonitor.increment(DiagnosticCounter.MILEAGE_HOLD)
        }

        // Prevent duplicate overlay/records for repeated OCR reads of the same offer
        val duplicate = repository.findRecentDuplicateOffer(parsed.fingerprint, windowMs = 20_000L)
        if (duplicate != null && _liveOverlay.value?.offer?.fingerprint == parsed.fingerprint) {
            _statusBannerMessage.value = "Duplicate capture ignored for ${parsed.merchantName}"
            return
        }

        // If a brand-new offer replaces an earlier unactioned overlay, cancel stale automation
        _liveOverlay.value?.let { oldOverlay ->
            if (oldOverlay.offer.fingerprint != parsed.fingerprint) {
                automationMachine.cancelPendingDecision(oldOverlay.offer.id)
            }
        }

        val now = System.currentTimeMillis()
        val offerId = "offer_${UUID.randomUUID().toString().take(10)}"
        val anonId = "ORD-${offerId.takeLast(4).uppercase()}"

        val observations = repository.getAllMerchantObservations()
        val (daiDelta, _) = daiEngine.computeAdaptiveDurationDeltaMinutes(parsed.merchantLocationId, observations, now)
        val canApplyDai = currentSettings.daiAdaptiveRatingEnabled &&
            observations.size >= com.example.dashwise.intelligence.AdaptiveIntelligenceEngine.MIN_TOTAL_OBSERVATIONS_FOR_ADAPTIVE_MODE

        val isAddOnContext = activeSession != null &&
            activeSession.platform == platformHint &&
            (parsed.isAddOn || currentSettings.addOnRecognition)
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
                projectedCombinedSummary = "Combined: $${"%.2f".format(addOnEval.projectedCombinedPayout)} • " +
                    "${"%.1f".format(addOnEval.projectedCombinedMileage)} mi • ${addOnEval.projectedCombinedDropoffs} stops"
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

        val commitStart = System.currentTimeMillis()
        val isReadyForAction = parsed.isEconomicsValid && !rating.isRatingWithheld
        val offerEntity = OfferEntity(
            id = offerId,
            anonymousOrderId = anonId,
            fingerprint = parsed.fingerprint,
            platform = parsed.platform,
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
            status = if (isReadyForAction) OfferStatus.OFFER_VERIFIED else OfferStatus.NEEDS_REVIEW,
            workflowType = parsed.workflowType,
            requirementsCsv = parsed.requirements.joinToString(",") { it.name },
            potentialAdditionalTip = parsed.potentialAdditionalTip,
            isHeavyItem = parsed.isHeavyItem,
            isSimulated = false,
            createdAt = now
        )
        repository.upsertOffer(offerEntity)
        repository.recordLifecycleEvent(offerId, anonId, "NEW", "Offer captured (${parsed.platform.displayName})", now)

        if (isReadyForAction) {
            performanceMonitor.increment(DiagnosticCounter.RECOGNIZED_OFFER)
            if (isAddOnContext) {
                performanceMonitor.increment(DiagnosticCounter.ADDON_CAPTURE_SUCCESS)
            }
            repository.recordLifecycleEvent(offerId, anonId, "VERIFIED", "Smart Rating ${rating.score} (${rating.category.label})", now + 1)
        } else {
            performanceMonitor.increment(DiagnosticCounter.UNVERIFIED_SIGNAL)
            repository.recordLifecycleEvent(offerId, anonId, "VERIFICATION_HOLD", ruleEval.reasons.joinToString("; "), now + 1)
        }

        val holdReason = parsed.payoutHoldReason ?: parsed.mileageHoldReason ?: rating.withheldReason
        val overlayState = LiveOfferOverlayState(
            offer = offerEntity,
            parsed = parsed,
            rating = rating,
            ruleEvaluation = ruleEval,
            isCheckingHold = !isReadyForAction,
            holdReason = holdReason,
            isPendingAutomation = false,
            pendingAction = ruleEval.recommendedAction,
            projectedCombinedSummary = projectedCombinedSummary
        )
        _liveOverlay.value = overlayState
        performanceMonitor.increment(DiagnosticCounter.OVERLAY_SHOWN)
        repository.recordLifecycleEvent(offerId, anonId, "OVERLAY", "Overlay displayed", now + 2)
        performanceMonitor.recordLatency(LatencyStage.COMMIT, (System.currentTimeMillis() - commitStart).coerceAtLeast(1L))

        if (isReadyForAction) {
            soundManager.playForOffer(parsed.fingerprint, rating.score, currentSettings)
        }
    }

    /** Re-evaluates any stored offer deterministically against the active profile for the expandable math breakdown (Step 21). */
    fun evaluateOfferBreakdown(offer: OfferEntity, profile: RuleProfileEntity): SmartRatingResult {
        return ratingEngine.evaluate(
            input = offerRatingInputForBreakdown(offer),
            profile = profile
        )
    }

    companion object {
        internal fun offerRatingInputForBreakdown(offer: OfferEntity): SmartRatingInput = SmartRatingInput(
            offeredPayout = offer.effectivePayout,
            listedMileage = offer.effectiveMileage,
            estimatedMinutes = offer.estimatedMinutes,
            pickupCount = offer.pickupCount,
            dropoffCount = offer.dropoffCount,
            isShopping = offer.isShopping,
            shoppingItemCount = offer.shoppingItemCount,
            shoppingUnitCount = offer.shoppingUnitCount,
            isAddOn = offer.isAddOn,
            isHeavyItem = offer.isHeavyItem,
            platformDurationIncludesShopping = true
        )
    }

    fun restoreSmartRulesDefaults(profile: RuleProfileEntity) {
        val current = _profilesState.value.firstOrNull { it.id == profile.id } ?: currentSelectedProfile()
        val restored = DashWiseRepository.factoryDefaultsFor(current)
        applyImmediateProfileUpdate(restored)
        pendingProfileMutations.incrementAndGet()
        viewModelScope.launch {
            try {
                profilePersistMutex.withLock {
                    repository.saveProfile(restored)
                    syncAutomationModeWithProfile(restored, unpauseIfEnabled = false)
                }
                _statusBannerMessage.value = "Restored Smart Rules factory defaults for '${restored.name}'"
            } finally {
                if (pendingProfileMutations.decrementAndGet() == 0) {
                    refreshProfilesFromDb()
                }
            }
        }
    }

    fun cancelPendingAutomation() {
        val overlay = _liveOverlay.value ?: return
        automationMachine.cancelPendingDecision(overlay.offer.id)
        _liveOverlay.value = overlay.copy(isPendingAutomation = false)
    }

    fun acceptOverlayOffer() {
        val overlay = _liveOverlay.value ?: return
        automationMachine.cancelPendingDecision(overlay.offer.id)
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            applyAcceptance(overlay, now, now, now)
        }
    }

    fun declineOverlayOffer() {
        val overlay = _liveOverlay.value ?: return
        automationMachine.cancelPendingDecision(overlay.offer.id)
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            applyDecline(overlay, now, now, null, now)
        }
    }

    fun dismissOverlay() {
        val overlay = _liveOverlay.value ?: return
        automationMachine.cancelPendingDecision(overlay.offer.id)
        _liveOverlay.value = null
    }

    private suspend fun applyAcceptance(
        overlay: LiveOfferOverlayState,
        decisionRequestedAt: Long,
        tapAt: Long?,
        verifiedAt: Long?
    ) {
        val now = verifiedAt ?: System.currentTimeMillis()
        val currentSettings = settingsStore.settingsFlow.first()
        val activeSession = repository.getActiveDeliverySession()
        val profile = repository.getSelectedProfileOrDefault()

        val shouldMergeIntoActiveStack = activeSession != null &&
            activeSession.id != overlay.offer.id &&
            activeSession.platform == overlay.offer.platform &&
            (overlay.offer.isAddOn || currentSettings.addOnRecognition)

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
                "Merged ${overlay.offer.merchantName} (+$${"%.2f".format(overlay.offer.offeredPayout)}) into ${result.allStops.size}x stack",
                now
            )
            _statusBannerMessage.value = "Added ${overlay.offer.merchantName} to active stack (${result.allStops.size} stops)"
        } else {
            val acceptedOffer = overlay.offer.copy(
                status = OfferStatus.ACCEPTED,
                decisionRequestedAt = decisionRequestedAt,
                nativeTapDispatchedAt = tapAt,
                outcomeVerifiedAt = now
            )
            repository.updateOffer(acceptedOffer)
            val stops = stackedManager.createInitialStopsForSession(
                parent = acceptedOffer,
                stopMerchants = overlay.parsed.stopMerchants,
                customerLabels = overlay.parsed.customerLabels,
                isMixedShoppingAndRestaurant = acceptedOffer.isMixedStack
            )
            repository.upsertStops(stops)
            repository.recordLifecycleEvent(acceptedOffer.id, acceptedOffer.anonymousOrderId, "ACCEPTED", "Offer accepted", now)
            _statusBannerMessage.value = "Accepted ${acceptedOffer.merchantName} ($${"%.2f".format(acceptedOffer.offeredPayout)})"
        }
        _liveOverlay.value = null
    }

    private suspend fun applyDecline(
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
        repository.recordLifecycleEvent(declined.id, declined.anonymousOrderId, "DECLINED", "Offer declined", now)
        _liveOverlay.value = null
        _statusBannerMessage.value = "Declined ${declined.merchantName}"
    }

    fun advanceActiveDeliveryStatus(targetStatus: OfferStatus) {
        viewModelScope.launch {
            val active = repository.getActiveDeliverySession() ?: return@launch
            val result = lifecycleEngine.transitionTo(active, targetStatus)
            repository.updateOffer(result.updatedOffer)
            repository.recordLifecycleEvent(active.id, active.anonymousOrderId, result.eventType, result.details)
            _statusBannerMessage.value = result.details
        }
    }

    fun verifyStopCompleted(
        stopId: String,
        evidenceKind: CompletionEvidenceKind,
        corroborated: Boolean = true,
        pinVerified: Boolean = false,
        signatureSubmitted: Boolean = false,
        idChecked: Boolean = false
    ) {
        viewModelScope.launch {
            val active = repository.getActiveDeliverySession() ?: return@launch
            val stops = repository.getStopsForSession(active.id)
            val evidence = CompletionEvidence(
                kind = evidenceKind,
                corroboratedByPlatformCompletion = corroborated,
                identityOrEligibilityChecked = idChecked,
                pinVerifiedByPlatform = pinVerified,
                signatureSubmittedByPlatform = signatureSubmitted,
                evidenceKey = "ev_${stopId}_${System.currentTimeMillis()}"
            )
            val update = stackedManager.markStopDelivered(active, stops, stopId, evidence)
            repository.upsertStops(update.updatedStops)
            repository.updateOffer(update.updatedParent)
            repository.recordLifecycleEvent(active.id, active.anonymousOrderId, update.eventType, update.details)

            if (update.progress.parentShouldComplete) {
                if (active.isStacked || update.updatedStops.size > 1) {
                    performanceMonitor.increment(DiagnosticCounter.STACKED_COMPLETION_SUCCESS)
                } else {
                    performanceMonitor.increment(DiagnosticCounter.SINGLE_COMPLETION_SUCCESS)
                }
                val currentSettings = settingsStore.settingsFlow.first()
                if (currentSettings.daiObservationEnabled) {
                    daiEngine.buildObservationFromCompletedOffer(update.updatedParent)?.let { obs ->
                        repository.recordMerchantObservation(obs)
                    }
                }
                multiAppReminderManager.onDeliveryFinished(active.id, canceled = false)
            } else if (update.updatedParent.status == OfferStatus.CANCELED) {
                multiAppReminderManager.onDeliveryFinished(active.id, canceled = true)
            }
            _statusBannerMessage.value = update.details
        }
    }

    fun cancelStop(stopId: String) {
        viewModelScope.launch {
            val active = repository.getActiveDeliverySession() ?: return@launch
            val stops = repository.getStopsForSession(active.id)
            val update = stackedManager.markStopCanceled(active, stops, stopId)
            repository.upsertStops(update.updatedStops)
            repository.updateOffer(update.updatedParent)
            repository.recordLifecycleEvent(active.id, active.anonymousOrderId, update.eventType, update.details)
            if (update.updatedParent.status == OfferStatus.CANCELED) {
                multiAppReminderManager.onDeliveryFinished(active.id, canceled = true)
            } else if (update.progress.parentShouldComplete) {
                multiAppReminderManager.onDeliveryFinished(active.id, canceled = false)
            }
            _statusBannerMessage.value = update.details
        }
    }

    fun resetStaleActiveDelivery() {
        viewModelScope.launch {
            val active = repository.getActiveDeliverySession() ?: return@launch
            val result = lifecycleEngine.resetStaleActiveDelivery(active)
            repository.updateOffer(result.updatedOffer)
            repository.recordLifecycleEvent(active.id, active.anonymousOrderId, result.eventType, result.details)
            multiAppReminderManager.onDeliveryFinished(active.id, canceled = true)
            _statusBannerMessage.value = "Active delivery safely reset to Needs Review (financials preserved)"
        }
    }

    fun markOfferManuallyAccepted(offerId: String) {
        viewModelScope.launch {
            val accepted = liveCoordinator.confirmManualAccepted(offerId)
            if (accepted != null) {
                val companion = com.example.dashwise.services.MultiAppReminderManager.companionPlatformFor(accepted.platform)
                _statusBannerMessage.value = if (companion != null) {
                    "Accepted ${accepted.merchantName} • Reminder: Pause ${com.example.dashwise.services.MultiAppReminderManager.displayLabelFor(companion)}?"
                } else {
                    "Marked ${accepted.merchantName} accepted"
                }
            }
        }
    }

    fun mergeOfferIntoActiveStack(offerId: String) {
        viewModelScope.launch {
            val active = repository.getActiveDeliverySession() ?: return@launch
            val candidate = repository.getOfferById(offerId) ?: return@launch
            if (candidate.id == active.id || candidate.parentSessionId != null) return@launch
            val now = System.currentTimeMillis()
            val existingStops = repository.getStopsForSession(active.id)
            val result = addonManager.acceptAddOn(
                activeParent = active,
                existingStops = existingStops,
                addOnOffer = candidate.copy(isAddOn = true),
                profile = selectedProfile.value,
                now = now
            )
            repository.updateOffer(result.updatedParentSession)
            repository.updateOffer(result.linkedAddOnRecord)
            repository.upsertStops(result.allStops)
            repository.recordLifecycleEvent(
                active.id,
                active.anonymousOrderId,
                "ADDON_LINKED",
                "Manually merged ${candidate.merchantName} (+$${"%.2f".format(candidate.offeredPayout)}) into ${result.allStops.size}x stack",
                now
            )
            _statusBannerMessage.value = "Added ${candidate.merchantName} to current stack (${result.allStops.size} stops)"
        }
    }

    // Manual corrections in Offer Detail view
    fun updateOfferDetails(
        offerId: String,
        newStatus: OfferStatus,
        verifiedFinalPayout: Double?,
        correctedMileage: Double?,
        notes: String
    ) {
        viewModelScope.launch {
            val existing = repository.getOfferById(offerId) ?: return@launch
            val stops = repository.getStopsForSession(offerId)
            val remainingStops = stops.count { !it.status.isTerminal() }
            if (newStatus.isCompletedOrReconciled() && stops.size > 1 && remainingStops > 0) {
                val updatedFieldsOnly = existing.copy(
                    verifiedFinalPayout = verifiedFinalPayout,
                    actualMileage = correctedMileage,
                    notes = notes.trim()
                )
                repository.updateOffer(updatedFieldsOnly)
                _statusBannerMessage.value = "Deliver or cancel each stop individually ($remainingStops remaining) to complete this stacked order"
                return@launch
            }
            val updated = existing.copy(
                status = newStatus,
                verifiedFinalPayout = verifiedFinalPayout,
                actualMileage = correctedMileage,
                notes = notes.trim(),
                completedAt = if (newStatus.isCompletedOrReconciled()) existing.completedAt ?: System.currentTimeMillis() else existing.completedAt
            )
            repository.updateOffer(updated)
            repository.recordLifecycleEvent(existing.id, existing.anonymousOrderId, "MANUAL_UPDATE", "Driver updated status/financials")
            if (newStatus.isCompletedOrReconciled() && !existing.status.isCompletedOrReconciled()) {
                val currentSettings = settingsStore.settingsFlow.first()
                if (currentSettings.daiObservationEnabled) {
                    daiEngine.buildObservationFromCompletedOffer(updated)?.let { obs ->
                        repository.recordMerchantObservation(obs)
                    }
                }
                multiAppReminderManager.onDeliveryFinished(existing.id, canceled = false)
            } else if (newStatus == OfferStatus.CANCELED && existing.status != OfferStatus.CANCELED) {
                multiAppReminderManager.onDeliveryFinished(existing.id, canceled = true)
            }
            _statusBannerMessage.value = "Saved changes for ${existing.merchantName}"
        }
    }

    fun resolveStopManually(offerId: String, stopId: String, newStatus: StopStatus) {
        viewModelScope.launch {
            val parent = repository.getOfferById(offerId) ?: return@launch
            val stops = repository.getStopsForSession(offerId)
            val now = System.currentTimeMillis()
            val update = when (newStatus) {
                StopStatus.DELIVERED -> {
                    val target = stops.firstOrNull { it.id == stopId } ?: return@launch
                    val evidence = CompletionEvidence(
                        kind = CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED,
                        corroboratedByPlatformCompletion = true,
                        identityOrEligibilityChecked = true,
                        pinVerifiedByPlatform = true,
                        signatureSubmittedByPlatform = true,
                        evidenceKey = "manual_${stopId}_$now",
                        observedAt = now
                    )
                    stackedManager.markStopDelivered(parent, stops, target.id, evidence)
                }
                StopStatus.CANCELED -> stackedManager.markStopCanceled(parent, stops, stopId, now)
                else -> {
                    val updatedStops = stops.map { if (it.id == stopId) it.copy(status = newStatus) else it }
                    val progress = stackedManager.computeProgress(updatedStops)
                    repository.upsertStops(updatedStops)
                    repository.recordLifecycleEvent(offerId, parent.anonymousOrderId, "STOP_RESOLVED", "Stop set to ${newStatus.label}")
                    _statusBannerMessage.value = "Updated stop (${progress.progressText})"
                    return@launch
                }
            }
            repository.upsertStops(update.updatedStops)
            repository.updateOffer(update.updatedParent)
            repository.recordLifecycleEvent(offerId, parent.anonymousOrderId, update.eventType, update.details, now)
            if (update.progress.parentShouldComplete && !parent.status.isCompletedOrReconciled()) {
                if (parent.isStacked || update.updatedStops.size > 1) {
                    performanceMonitor.increment(DiagnosticCounter.STACKED_COMPLETION_SUCCESS)
                } else {
                    performanceMonitor.increment(DiagnosticCounter.SINGLE_COMPLETION_SUCCESS)
                }
                val currentSettings = settingsStore.settingsFlow.first()
                if (currentSettings.daiObservationEnabled) {
                    daiEngine.buildObservationFromCompletedOffer(update.updatedParent)?.let { obs ->
                        repository.recordMerchantObservation(obs)
                    }
                }
                multiAppReminderManager.onDeliveryFinished(offerId, canceled = false)
            } else if (update.updatedParent.status == OfferStatus.CANCELED && parent.status != OfferStatus.CANCELED) {
                multiAppReminderManager.onDeliveryFinished(offerId, canceled = true)
            }
            _statusBannerMessage.value = update.details
        }
    }

    fun addAdditionalTipToOffer(offerId: String, tipAmount: Double) {
        viewModelScope.launch {
            val offer = repository.getOfferById(offerId) ?: return@launch
            val key = "tip_${offerId}_${"%.2f".format(tipAmount)}_${System.currentTimeMillis() / 10000}"
            val res = earningsEngine.applyAdditionalTip(offer, tipAmount, key)
            if (res.applied) {
                repository.updateOffer(res.updatedOffer)
                performanceMonitor.increment(DiagnosticCounter.TIP_RECONCILIATION)
                repository.recordLifecycleEvent(offer.id, offer.anonymousOrderId, "TIP_RECONCILED", "+$${"%.2f".format(tipAmount)} additional tip")
                _statusBannerMessage.value = "Recorded +$${"%.2f".format(tipAmount)} additional tip"
            } else if (res.duplicatePrevented) {
                _statusBannerMessage.value = "Duplicate tip credit prevented"
            }
        }
    }

    // Settings & Automation Controls
    fun togglePauseAutomation() {
        viewModelScope.launch {
            settingsStore.updateSettings {
                val nextPaused = !it.isPaused
                if (nextPaused) liveCoordinator.hideAllOverlays()
                it.copy(isPaused = nextPaused)
            }
        }
    }

    fun setAutomationMode(mode: AutomationMode) {
        val current = currentSelectedProfile()
        val syncedProfile = when (mode) {
            AutomationMode.MONITORING_ONLY -> current.copy(autoAcceptEnabled = false, autoDeclineEnabled = false)
            AutomationMode.AUTO_ACCEPT -> current.copy(autoAcceptEnabled = true, autoDeclineEnabled = false)
            AutomationMode.AUTO_DECLINE -> current.copy(autoAcceptEnabled = false, autoDeclineEnabled = true)
            AutomationMode.FULL_AUTOMATION -> current.copy(autoAcceptEnabled = true, autoDeclineEnabled = true)
            AutomationMode.PAUSED -> current
        }
        if (syncedProfile != current) {
            applyImmediateProfileUpdate(syncedProfile)
        }
        pendingProfileMutations.incrementAndGet()
        viewModelScope.launch {
            try {
                settingsStore.updateSettings {
                    if (mode == AutomationMode.PAUSED) {
                        liveCoordinator.hideAllOverlays()
                        it.copy(isPaused = true)
                    } else {
                        it.copy(automationMode = mode, isPaused = false)
                    }
                }
                if (syncedProfile != current) {
                    profilePersistMutex.withLock {
                        repository.saveProfile(syncedProfile)
                    }
                }
            } finally {
                if (pendingProfileMutations.decrementAndGet() == 0) {
                    refreshProfilesFromDb()
                }
            }
        }
    }

    fun updateSettings(transform: (DashWiseSettings) -> DashWiseSettings) {
        viewModelScope.launch {
            settingsStore.updateSettings(transform)
        }
    }

    fun addOrUpdateBlockedMerchant(name: String, autoDecline: Boolean = true) {
        val cleaned = name.trim()
        if (cleaned.isEmpty()) return
        val normalized = com.example.dashwise.model.BlockedMerchant.normalizeMerchantKey(cleaned)
        if (normalized.isEmpty()) return
        updateSettings { current ->
            val existingIdx = current.blockedMerchants.indexOfFirst {
                com.example.dashwise.model.BlockedMerchant.normalizeMerchantKey(it.name) == normalized
            }
            val updatedList = if (existingIdx >= 0) {
                current.blockedMerchants.toMutableList().apply {
                    this[existingIdx] = com.example.dashwise.model.BlockedMerchant(name = cleaned, autoDecline = autoDecline)
                }
            } else {
                current.blockedMerchants + com.example.dashwise.model.BlockedMerchant(name = cleaned, autoDecline = autoDecline)
            }
            current.copy(blockedMerchants = updatedList)
        }
    }

    fun toggleBlockedMerchantAutoDecline(name: String, autoDecline: Boolean) {
        val normalized = com.example.dashwise.model.BlockedMerchant.normalizeMerchantKey(name)
        updateSettings { current ->
            current.copy(
                blockedMerchants = current.blockedMerchants.map { item ->
                    if (com.example.dashwise.model.BlockedMerchant.normalizeMerchantKey(item.name) == normalized) {
                        item.copy(autoDecline = autoDecline)
                    } else {
                        item
                    }
                }
            )
        }
    }

    fun removeBlockedMerchant(name: String) {
        val normalized = com.example.dashwise.model.BlockedMerchant.normalizeMerchantKey(name)
        updateSettings { current ->
            current.copy(
                blockedMerchants = current.blockedMerchants.filterNot {
                    com.example.dashwise.model.BlockedMerchant.normalizeMerchantKey(it.name) == normalized
                }
            )
        }
    }

    fun previewAutoAcceptSound() {
        soundManager.playAutoAcceptCashRegister(
            offerId = "preview_accept_${System.currentTimeMillis()}",
            settings = settings.value,
            bypassDedup = true
        )
    }

    fun previewAutoDeclineSound() {
        soundManager.playAutoDeclineFailure(
            offerId = "preview_decline_${System.currentTimeMillis()}",
            settings = settings.value,
            bypassDedup = true
        )
    }

    private fun currentSelectedProfile(): RuleProfileEntity {
        val list = _profilesState.value
        return list.firstOrNull { it.isSelected }
            ?: list.firstOrNull()
            ?: DashWiseRepository.defaultProfiles().first()
    }

    private fun applyImmediateProfileUpdate(updated: RuleProfileEntity) {
        _profilesState.update { list ->
            val exists = list.any { it.id == updated.id }
            if (exists) {
                list.map { if (it.id == updated.id) updated else it }
            } else {
                list + updated
            }
        }
    }

    private suspend fun refreshProfilesFromDb() {
        val fresh = repository.getAllProfilesSnapshot()
        if (fresh.isNotEmpty() && pendingProfileMutations.get() == 0) {
            _profilesState.value = fresh
        }
    }

    private suspend fun syncAutomationModeWithProfile(
        profile: RuleProfileEntity,
        unpauseIfEnabled: Boolean
    ) {
        settingsStore.updateSettings { cur ->
            val nextMode = when {
                profile.autoAcceptEnabled && profile.autoDeclineEnabled -> AutomationMode.FULL_AUTOMATION
                profile.autoAcceptEnabled -> AutomationMode.AUTO_ACCEPT
                profile.autoDeclineEnabled -> AutomationMode.AUTO_DECLINE
                else -> AutomationMode.MONITORING_ONLY
            }
            val nextPaused = if (unpauseIfEnabled && (profile.autoAcceptEnabled || profile.autoDeclineEnabled)) {
                false
            } else {
                cur.isPaused
            }
            cur.copy(automationMode = nextMode, isPaused = nextPaused)
        }
    }

    /**
     * Guarantees DataStore's `automationMode` and the selected profile's `autoAcceptEnabled` /
     * `autoDeclineEnabled` switches never silently disagree after startup, profile deletion,
     * or backup restore (which would otherwise cause RuleEvaluator to block automation).
     */
    private suspend fun reconcileAutomationModeAndSelectedProfile(preferSettings: Boolean = false) {
        profilePersistMutex.withLock {
            val active = repository.getSelectedProfileOrDefault()
            val currentSettings = settingsStore.settingsFlow.first()
            val profileHasAuto = active.autoAcceptEnabled || active.autoDeclineEnabled
            val modeHasAuto = currentSettings.automationMode == AutomationMode.AUTO_ACCEPT ||
                currentSettings.automationMode == AutomationMode.AUTO_DECLINE ||
                currentSettings.automationMode == AutomationMode.FULL_AUTOMATION

            if (preferSettings) {
                // When restoring settings from backup, keep restored settings authoritative and align profile toggles
                val aligned = when (currentSettings.automationMode) {
                    AutomationMode.MONITORING_ONLY -> active.copy(autoAcceptEnabled = false, autoDeclineEnabled = false)
                    AutomationMode.AUTO_ACCEPT -> active.copy(autoAcceptEnabled = true, autoDeclineEnabled = false)
                    AutomationMode.AUTO_DECLINE -> active.copy(autoAcceptEnabled = false, autoDeclineEnabled = true)
                    AutomationMode.FULL_AUTOMATION -> active.copy(autoAcceptEnabled = true, autoDeclineEnabled = true)
                    AutomationMode.PAUSED -> active
                }
                if (aligned != active) {
                    repository.saveProfile(aligned.copy(updatedAt = System.currentTimeMillis()))
                }
                return
            }

            when {
                profileHasAuto -> {
                    syncAutomationModeWithProfile(active, unpauseIfEnabled = false)
                }
                modeHasAuto -> {
                    val aligned = when (currentSettings.automationMode) {
                        AutomationMode.AUTO_ACCEPT -> active.copy(autoAcceptEnabled = true, autoDeclineEnabled = false)
                        AutomationMode.AUTO_DECLINE -> active.copy(autoAcceptEnabled = false, autoDeclineEnabled = true)
                        AutomationMode.FULL_AUTOMATION -> active.copy(autoAcceptEnabled = true, autoDeclineEnabled = true)
                        else -> active
                    }
                    if (aligned != active) {
                        repository.saveProfile(aligned.copy(updatedAt = System.currentTimeMillis()))
                    }
                }
            }
        }
    }

    // Rule Profiles
    fun selectProfile(profileId: String) {
        var newlySelected: RuleProfileEntity? = null
        _profilesState.update { list ->
            if (list.none { it.id == profileId }) {
                list
            } else {
                list.map { item ->
                    val updated = item.copy(isSelected = item.id == profileId)
                    if (updated.isSelected) newlySelected = updated
                    updated
                }
            }
        }
        val target = newlySelected
        pendingProfileMutations.incrementAndGet()
        viewModelScope.launch {
            try {
                profilePersistMutex.withLock {
                    repository.selectProfile(profileId)
                    val active = target ?: repository.getSelectedProfileOrDefault()
                    syncAutomationModeWithProfile(active, unpauseIfEnabled = false)
                }
            } finally {
                if (pendingProfileMutations.decrementAndGet() == 0) {
                    refreshProfilesFromDb()
                }
            }
        }
    }

    fun updateSelectedProfile(transform: (RuleProfileEntity) -> RuleProfileEntity) {
        var previousProfile: RuleProfileEntity? = null
        var updatedProfile: RuleProfileEntity? = null
        _profilesState.update { list ->
            val current = list.firstOrNull { it.isSelected }
                ?: list.firstOrNull()
                ?: DashWiseRepository.defaultProfiles().first()
            val next = transform(current).copy(
                id = current.id,
                isSelected = true,
                updatedAt = System.currentTimeMillis()
            )
            previousProfile = current
            updatedProfile = next
            if (list.any { it.id == next.id }) {
                list.map { if (it.id == next.id) next else it }
            } else {
                list + next
            }
        }
        val previous = previousProfile ?: return
        val updated = updatedProfile ?: return
        if (updated == previous) return

        val switchesChanged = updated.autoAcceptEnabled != previous.autoAcceptEnabled ||
            updated.autoDeclineEnabled != previous.autoDeclineEnabled
        val turnedOnSwitch = (updated.autoAcceptEnabled && !previous.autoAcceptEnabled) ||
            (updated.autoDeclineEnabled && !previous.autoDeclineEnabled)

        pendingProfileMutations.incrementAndGet()
        viewModelScope.launch {
            try {
                profilePersistMutex.withLock {
                    repository.saveProfile(updated)
                    if (switchesChanged) {
                        syncAutomationModeWithProfile(updated, unpauseIfEnabled = turnedOnSwitch)
                    }
                }
            } finally {
                if (pendingProfileMutations.decrementAndGet() == 0) {
                    refreshProfilesFromDb()
                }
            }
        }
    }

    fun saveProfile(profile: RuleProfileEntity) {
        val existing = _profilesState.value.firstOrNull { it.id == profile.id } ?: currentSelectedProfile()
        val authoritativeSelected = existing.isSelected
        val updated = profile.copy(
            isSelected = authoritativeSelected,
            updatedAt = System.currentTimeMillis()
        )
        applyImmediateProfileUpdate(updated)

        val switchesChanged = updated.autoAcceptEnabled != existing.autoAcceptEnabled ||
            updated.autoDeclineEnabled != existing.autoDeclineEnabled
        val turnedOnSwitch = (updated.autoAcceptEnabled && !existing.autoAcceptEnabled) ||
            (updated.autoDeclineEnabled && !existing.autoDeclineEnabled)

        pendingProfileMutations.incrementAndGet()
        viewModelScope.launch {
            try {
                profilePersistMutex.withLock {
                    repository.saveProfile(updated)
                    if (switchesChanged && authoritativeSelected) {
                        syncAutomationModeWithProfile(updated, unpauseIfEnabled = turnedOnSwitch)
                    }
                }
            } finally {
                if (pendingProfileMutations.decrementAndGet() == 0) {
                    refreshProfilesFromDb()
                }
            }
        }
    }

    fun createNewProfile(name: String) {
        val base = currentSelectedProfile()
        pendingProfileMutations.incrementAndGet()
        viewModelScope.launch {
            try {
                profilePersistMutex.withLock {
                    val created = repository.createProfile(name, base)
                    repository.selectProfile(created.id)
                    syncAutomationModeWithProfile(created, unpauseIfEnabled = false)
                    _statusBannerMessage.value = "Created profile '${created.name}'"
                }
            } finally {
                if (pendingProfileMutations.decrementAndGet() == 0) {
                    refreshProfilesFromDb()
                }
            }
        }
    }

    fun duplicateProfile(profile: RuleProfileEntity) {
        pendingProfileMutations.incrementAndGet()
        viewModelScope.launch {
            try {
                profilePersistMutex.withLock {
                    val copy = repository.duplicateProfile(profile)
                    repository.selectProfile(copy.id)
                    syncAutomationModeWithProfile(copy, unpauseIfEnabled = false)
                    _statusBannerMessage.value = "Duplicated '${profile.name}'"
                }
            } finally {
                if (pendingProfileMutations.decrementAndGet() == 0) {
                    refreshProfilesFromDb()
                }
            }
        }
    }

    fun renameProfile(profile: RuleProfileEntity, newName: String) {
        if (newName.isBlank()) return
        val trimmed = newName.trim()
        val existing = _profilesState.value.firstOrNull { it.id == profile.id } ?: profile
        val updated = existing.copy(name = trimmed, updatedAt = System.currentTimeMillis())
        applyImmediateProfileUpdate(updated)
        pendingProfileMutations.incrementAndGet()
        viewModelScope.launch {
            try {
                profilePersistMutex.withLock {
                    repository.saveProfile(updated)
                }
                _statusBannerMessage.value = "Renamed profile to '$trimmed'"
            } finally {
                if (pendingProfileMutations.decrementAndGet() == 0) {
                    refreshProfilesFromDb()
                }
            }
        }
    }

    fun deleteProfile(profile: RuleProfileEntity) {
        pendingProfileMutations.incrementAndGet()
        viewModelScope.launch {
            try {
                profilePersistMutex.withLock {
                    val deleted = repository.deleteProfile(profile)
                    if (deleted) {
                        val active = repository.getSelectedProfileOrDefault()
                        syncAutomationModeWithProfile(active, unpauseIfEnabled = false)
                    }
                    _statusBannerMessage.value = if (deleted) "Deleted '${profile.name}'" else "At least one profile must remain"
                }
            } finally {
                if (pendingProfileMutations.decrementAndGet() == 0) {
                    refreshProfilesFromDb()
                }
            }
        }
    }

    // History filters & safe clearing
    fun updateHistoryFilter(transform: (HistoryFilterState) -> HistoryFilterState) {
        _historyFilter.value = transform(_historyFilter.value)
    }

    fun clearHistorySafely() {
        viewModelScope.launch {
            _liveOverlay.value?.let { overlay ->
                automationMachine.cancelPendingDecision(overlay.offer.id)
                _liveOverlay.value = null
            }
            liveCoordinator.hideAllOverlays()
            repository.clearHistorySafely()
            _statusBannerMessage.value = "Order cards cleared — all earnings, mileage, tax records, profiles & settings preserved"
        }
    }

    fun eraseTodayTotals() {
        viewModelScope.launch {
            val (start, end) = earningsEngine.computeDateBounds(ReportDateRange.TODAY)
            _liveOverlay.value?.let { overlay ->
                val ts = overlay.offer.completedAt ?: overlay.offer.createdAt
                if (ts in start..end) {
                    automationMachine.cancelPendingDecision(overlay.offer.id)
                    _liveOverlay.value = null
                }
            }
            liveCoordinator.hideAllOverlays()
            val safetyFile = backupManager.savePreWipeSafetySnapshot()
            repository.eraseDayTotals(start, end)
            _statusBannerMessage.value = if (safetyFile != null) {
                "Today's totals erased (safety backup saved: $safetyFile)"
            } else {
                "Today's orders and day totals erased"
            }
        }
    }

    fun eraseLiveOrderHistory(includeAdjustments: Boolean = false) {
        viewModelScope.launch {
            _liveOverlay.value?.let { overlay ->
                automationMachine.cancelPendingDecision(overlay.offer.id)
                _liveOverlay.value = null
            }
            liveCoordinator.hideAllOverlays()
            val safetyFile = backupManager.savePreWipeSafetySnapshot()
            repository.eraseLiveOrderHistory(includeAdjustments = includeAdjustments)
            _statusBannerMessage.value = if (safetyFile != null) {
                "History wiped (tax safety backup saved to Downloads/DashWise/$safetyFile)"
            } else {
                "All live order history erased (rule profiles & settings preserved)"
            }
        }
    }

    fun deleteOrder(offerId: String) {
        viewModelScope.launch {
            if (_liveOverlay.value?.offer?.id == offerId) {
                automationMachine.cancelPendingDecision(offerId)
                _liveOverlay.value = null
            }
            repository.deleteOrderById(offerId)
            _statusBannerMessage.value = "Order erased"
        }
    }

    // Reports & manual adjustments
    fun setReportDateRange(range: ReportDateRange) {
        _selectedReportRange.value = range
    }

    fun setCustomDateRange(startMillis: Long, endMillis: Long) {
        _customDateRange.value = startMillis to endMillis
        _selectedReportRange.value = ReportDateRange.CUSTOM
    }

    fun addManualEarningsAdjustment(amount: Double, merchant: String?, reason: String) {
        viewModelScope.launch {
            val adj = earningsEngine.createManualAdjustment(
                amount = amount,
                reason = reason,
                merchantName = merchant
            )
            repository.addEarningsAdjustment(adj)
            _statusBannerMessage.value = "Added manual earnings adjustment ($${"%.2f".format(amount)})"
        }
    }

    fun deleteManualAdjustment(id: String) {
        viewModelScope.launch {
            repository.deleteAdjustment(id)
            _statusBannerMessage.value = "Removed manual adjustment"
        }
    }

    fun generateCsvExport(): String {
        return earningsEngine.exportToCsv(
            offers = allOffers.value,
            adjustments = allAdjustments.value,
            vehicleExpensePerMile = selectedProfile.value.vehicleExpensePerMile
        )
    }

    // Diagnostics
    fun startDiagnosticSession() {
        viewModelScope.launch {
            val session = performanceMonitor.startNewSession()
            _statusBannerMessage.value = "Started diagnostic session ${session.id} (earnings untouched)"
        }
    }

    fun endDiagnosticSession() {
        viewModelScope.launch {
            val ended = performanceMonitor.endActiveSession()
            if (ended != null) {
                _statusBannerMessage.value = "Ended diagnostic session ${ended.id}"
            }
        }
    }

    fun formatDiagnosticReport(session: DiagnosticSessionEntity): String {
        return performanceMonitor.formatDiagnosticReport(session, recentLifecycleEvents.value)
    }

    fun pauseCompanionPlatform(activePlatform: DeliveryPlatform, sessionId: String? = null) {
        liveCoordinator.pauseCompanionPlatformNow(activePlatform, sessionId)
    }

    fun flushAutoBackupIfNeeded() {
        viewModelScope.launch {
            backupManager.autoBackupToDownloads(force = false)
        }
    }

    fun backupDataNow() {
        viewModelScope.launch {
            val status = backupManager.autoBackupToDownloads(force = true)
            _statusBannerMessage.value = if (status.lastError == null) {
                val gross = String.format(java.util.Locale.US, "$%.2f", status.totalGrossEarnings)
                val miles = String.format(java.util.Locale.US, "%.1f mi", status.totalMileage)
                "Backed up settings, ${status.profileCount} profiles, ${status.offerCount} orders ($gross • $miles), ${status.adjustmentCount} adj to ${status.locationLabel}"
            } else {
                "Backup failed: ${status.lastError}"
            }
        }
    }

    fun exportBackupToUri(uri: Uri) {
        viewModelScope.launch {
            runCatching { backupManager.exportBackupToUri(uri) }
                .onSuccess { status ->
                    val gross = String.format(java.util.Locale.US, "$%.2f", status.totalGrossEarnings)
                    val miles = String.format(java.util.Locale.US, "%.1f mi", status.totalMileage)
                    _statusBannerMessage.value =
                        "Exported settings, ${status.profileCount} profiles, ${status.offerCount} orders ($gross • $miles), ${status.adjustmentCount} adj"
                }
                .onFailure { err ->
                    _statusBannerMessage.value = "Export failed: ${err.message ?: "Unable to save file"}"
                }
        }
    }

    fun restoreBackupFromUri(uri: Uri) {
        viewModelScope.launch {
            runCatching { backupManager.restoreFromUri(uri) }
                .onSuccess { summary ->
                    reconcileAutomationModeAndSelectedProfile(preferSettings = summary.settingsRestored)
                    val refreshed = repository.getAllProfilesSnapshot()
                    if (refreshed.isNotEmpty()) {
                        _profilesState.value = refreshed
                    }
                    val settingsPrefix = if (summary.settingsRestored) "app settings, " else ""
                    _statusBannerMessage.value =
                        "Restored ${settingsPrefix}${summary.profileCount} profiles, ${summary.offerCount} orders, ${summary.adjustmentCount} adjustments"
                }
                .onFailure { err ->
                    _statusBannerMessage.value = "Restore failed: ${err.message ?: "Invalid backup file"}"
                }
        }
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DashWiseViewModel(container) as T
        }
    }
}
