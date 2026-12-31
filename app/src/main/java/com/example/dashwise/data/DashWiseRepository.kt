package com.example.dashwise.data

import com.example.dashwise.data.db.DashWiseDatabase
import com.example.dashwise.data.db.DeliveryStopEntity
import com.example.dashwise.data.db.DiagnosticSessionEntity
import com.example.dashwise.data.db.EarningsAdjustmentEntity
import com.example.dashwise.data.db.LifecycleEventEntity
import com.example.dashwise.data.db.MerchantObservationEntity
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.OfferStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import kotlin.math.abs

class DashWiseRepository(
    private val db: DashWiseDatabase
) {
    private val offerDao = db.offerDao()
    private val stopDao = db.deliveryStopDao()
    private val profileDao = db.ruleProfileDao()
    private val adjustmentDao = db.earningsAdjustmentDao()
    private val eventDao = db.lifecycleEventDao()
    private val diagnosticDao = db.diagnosticSessionDao()
    private val observationDao = db.merchantObservationDao()
    private val profileMutex = Mutex()

    companion object {
        val ACTIVE_STATUSES = listOf(
            OfferStatus.ACCEPTED,
            OfferStatus.TRAVELING_TO_MERCHANT,
            OfferStatus.ARRIVED_AT_MERCHANT,
            OfferStatus.PICKUP_VERIFICATION,
            OfferStatus.PICKUP_COMPLETED,
            OfferStatus.TRAVELING_TO_CUSTOMER,
            OfferStatus.ARRIVED_AT_CUSTOMER,
            OfferStatus.DROPOFF_VERIFICATION
        )

        fun defaultProfiles(now: Long = System.currentTimeMillis()): List<RuleProfileEntity> = listOf(
            RuleProfileEntity(
                id = "profile_weekday",
                name = "Weekday",
                isSelected = true,
                useCustomRules = false,
                autoAcceptEnabled = false,
                autoDeclineEnabled = false,
                deliveryTargetHourly = 20.00,
                deliveryTargetDollarsPerMile = 2.00,
                deliveryIdealDistance = 5.0,
                returnTravelAdjustmentPercent = 70.0,
                returnTravelSpeedMph = 25.0,
                vehicleMpg = 22.0,
                gasPricePerGallon = 3.41,
                fareBenchmark = 7.00,
                deliveryMinSmartRating = 70,
                autoAcceptMinScore = 80,
                autoDeclineBelowScore = 70,
                shoppingMaxDuration = 45,
                shoppingMinutesPerUniqueItem = 2.0,
                shoppingMinutesPerAdditionalUnit = 0.5,
                shoppingCheckoutMinutes = 5.0,
                quickShoppingProtectionEnabled = true,
                heavyItemPenaltyPoints = 10,
                customRatingBalanceEnabled = false,
                createdAt = now,
                updatedAt = now
            ),
            RuleProfileEntity(
                id = "profile_weekend",
                name = "Weekend",
                isSelected = false,
                useCustomRules = false,
                autoAcceptEnabled = false,
                autoDeclineEnabled = false,
                deliveryTargetHourly = 20.00,
                deliveryTargetDollarsPerMile = 2.00,
                deliveryIdealDistance = 5.0,
                returnTravelAdjustmentPercent = 70.0,
                returnTravelSpeedMph = 25.0,
                vehicleMpg = 22.0,
                gasPricePerGallon = 3.41,
                fareBenchmark = 7.00,
                deliveryMinSmartRating = 70,
                autoAcceptMinScore = 80,
                autoDeclineBelowScore = 70,
                shoppingMaxDuration = 45,
                shoppingMinutesPerUniqueItem = 2.0,
                shoppingMinutesPerAdditionalUnit = 0.5,
                shoppingCheckoutMinutes = 5.0,
                quickShoppingProtectionEnabled = true,
                heavyItemPenaltyPoints = 10,
                customRatingBalanceEnabled = false,
                createdAt = now + 1,
                updatedAt = now + 1
            )
        )

        /**
         * Restores factory Smart Rules defaults for a profile while preserving its identity, name, and selection state (Step 19).
         */
        fun factoryDefaultsFor(existing: RuleProfileEntity, now: Long = System.currentTimeMillis()): RuleProfileEntity {
            return RuleProfileEntity(
                id = existing.id,
                name = existing.name,
                isSelected = existing.isSelected,
                createdAt = existing.createdAt,
                updatedAt = now
            )
        }
    }

    val allOffers: Flow<List<OfferEntity>> = offerDao.observeAllOffers()
    val visibleHistoryOffers: Flow<List<OfferEntity>> = offerDao.observeVisibleHistoryOffers()
    val activeDeliverySession: Flow<OfferEntity?> = offerDao.observeActiveDeliverySession(ACTIVE_STATUSES)
    val allStops: Flow<List<DeliveryStopEntity>> = stopDao.observeAllStops()
    val allProfiles: Flow<List<RuleProfileEntity>> = profileDao.observeAllProfiles()
    val selectedProfile: Flow<RuleProfileEntity?> = profileDao.observeSelectedProfile()
    val allAdjustments: Flow<List<EarningsAdjustmentEntity>> = adjustmentDao.observeAllAdjustments()
    val recentLifecycleEvents: Flow<List<LifecycleEventEntity>> = eventDao.observeRecentEvents(150)
    val allDiagnosticSessions: Flow<List<DiagnosticSessionEntity>> = diagnosticDao.observeAllSessions()
    val activeDiagnosticSession: Flow<DiagnosticSessionEntity?> = diagnosticDao.observeActiveSession()
    val allMerchantObservations: Flow<List<MerchantObservationEntity>> = observationDao.observeAllObservations()

    suspend fun ensureDefaultProfilesSeeded() {
        profileMutex.withLock {
            ensureDefaultProfilesSeededLocked()
        }
    }

    private suspend fun ensureDefaultProfilesSeededLocked() {
        val existing = profileDao.getAllProfiles()
        if (existing.isEmpty()) {
            profileDao.upsertAll(defaultProfiles())
        } else if (existing.none { it.isSelected }) {
            profileDao.selectProfileAtomically(existing.first().id)
        }
    }

    suspend fun getAllOffersSnapshot(): List<OfferEntity> = offerDao.getAllOffersSnapshot()
    suspend fun getOfferById(id: String): OfferEntity? = offerDao.getById(id)
    fun observeOfferById(id: String): Flow<OfferEntity?> = offerDao.observeById(id)
    suspend fun findRecentDuplicateOffer(fingerprint: String, windowMs: Long = 45_000L, now: Long = System.currentTimeMillis()): OfferEntity? =
        offerDao.findRecentByFingerprint(fingerprint, now - windowMs)

    /**
     * Exact + fuzzy duplicate offer guard: prevents catching the same offer twice even if
     * the floating overlay closed, the user scrolled back over the same Shipt Open Metro order,
     * or merchant text/mileage shifted slightly between Accessibility and OCR reads.
     */
    suspend fun findRecentMatchingOffer(
        platform: DeliveryPlatform,
        fingerprint: String,
        merchantName: String,
        offeredPayout: Double?,
        listedMileage: Double?,
        dropoffCount: Int,
        isAddOn: Boolean,
        windowMs: Long,
        now: Long = System.currentTimeMillis()
    ): OfferEntity? {
        offerDao.findRecentByFingerprint(fingerprint, now - windowMs)?.let { return it }

        val recentSamePlatform = offerDao.getRecentOffersByPlatform(platform, now - windowMs)
        return recentSamePlatform.firstOrNull { existing ->
            if (existing.isAddOn != isAddOn) return@firstOrNull false

            val samePayout = offeredPayout != null &&
                offeredPayout > 0.0 &&
                existing.offeredPayout > 0.0 &&
                abs(existing.offeredPayout - offeredPayout) <= 0.01

            val bothHaveMiles = listedMileage != null && listedMileage > 0.0 && existing.listedMileage > 0.0
            val mileDiff = if (bothHaveMiles) abs(existing.listedMileage - listedMileage!!) else Double.MAX_VALUE
            val sameMiles = bothHaveMiles && mileDiff <= 0.25
            val closeMiles = bothHaveMiles && mileDiff <= 0.6
            val eitherMissingMiles = !bothHaveMiles
            val hasRealMerchant = merchantName != "Unknown Merchant" && existing.merchantName != "Unknown Merchant"
            val merchantCompatible = existing.merchantName.equals(merchantName, ignoreCase = true) ||
                existing.merchantName == "Unknown Merchant" ||
                merchantName == "Unknown Merchant" ||
                existing.merchantName.contains(merchantName, ignoreCase = true) ||
                merchantName.contains(existing.merchantName, ignoreCase = true)

            // 1. Standard duplicate guard (same payout + same miles, or same payout + compatible merchant)
            if (samePayout && (sameMiles || (eitherMissingMiles && merchantCompatible))) {
                return@firstOrNull true
            }
            if (samePayout && hasRealMerchant && merchantCompatible && closeMiles && (now - existing.createdAt) <= 10 * 60_000L) {
                return@firstOrNull true
            }

            // 2. Active offer-card refinement guard (within 30s while offer is still open/held):
            // Update the SAME card in place when payout, mileage, merchant, or stack count finishes loading!
            val isOpenOffer = existing.status in setOf(
                OfferStatus.OFFER_RECEIVED,
                OfferStatus.OFFER_VERIFIED,
                OfferStatus.NEEDS_REVIEW
            )
            val isFreshCapture = (now - existing.createdAt) <= 30_000L
            if (isOpenOffer && isFreshCapture) {
                val exactMerchantMatch = hasRealMerchant && (
                    existing.merchantName.equals(merchantName, ignoreCase = true) ||
                        existing.merchantName.contains(merchantName, ignoreCase = true) ||
                        merchantName.contains(existing.merchantName, ignoreCase = true)
                    )
                if (exactMerchantMatch && (sameMiles || eitherMissingMiles || existing.status == OfferStatus.NEEDS_REVIEW)) {
                    return@firstOrNull true
                }
                if (sameMiles && merchantCompatible && (existing.status == OfferStatus.NEEDS_REVIEW || existing.offeredPayout <= 0.0)) {
                    return@firstOrNull true
                }
            }
            false
        }
    }

    suspend fun getActiveDeliverySession(): OfferEntity? = offerDao.getActiveDeliverySession(ACTIVE_STATUSES)
    suspend fun getLinkedAddOns(parentId: String): List<OfferEntity> = offerDao.getLinkedAddOns(parentId)
    fun observeLinkedAddOns(parentId: String): Flow<List<OfferEntity>> = offerDao.observeLinkedAddOns(parentId)

    suspend fun upsertOffer(offer: OfferEntity) = offerDao.upsert(offer)
    suspend fun updateOffer(offer: OfferEntity) = offerDao.update(offer)

    /**
     * Safely clears visible offer history without deleting financial records, earnings,
     * saved profiles, adjustments, or active delivery sessions.
     */
    suspend fun clearHistorySafely() {
        offerDao.markHistoryClearedPreservingFinancials(ACTIVE_STATUSES)
    }

    /**
     * Permanently erases all live order history, stops, lifecycle events, and merchant observations
     * (and optionally manual earnings adjustments) while preserving saved rule profiles and settings.
     */
    suspend fun eraseLiveOrderHistory(includeAdjustments: Boolean = false) {
        stopDao.deleteAllStops()
        eventDao.deleteAllEvents()
        observationDao.deleteAllObservations()
        offerDao.deleteAllOffers()
        if (includeAdjustments) {
            adjustmentDao.deleteAllAdjustments()
        }
    }

    /**
     * Permanently erases all orders, child stops, events, observations, and manual adjustments
     * falling within the specified day/time bounds while leaving other days, profiles, and settings intact.
     */
    suspend fun eraseDayTotals(startMillis: Long, endMillis: Long): Int {
        val primaryIds = offerDao.getOfferIdsInTimeRange(startMillis, endMillis)
        val linkedIds = if (primaryIds.isNotEmpty()) offerDao.getLinkedAddOnIds(primaryIds) else emptyList()
        val allIds = (primaryIds + linkedIds).distinct()
        if (allIds.isNotEmpty()) {
            stopDao.deleteForSessions(allIds)
            eventDao.deleteForOffers(allIds)
            observationDao.deleteForOffers(allIds)
            offerDao.deleteByIds(allIds)
        }
        observationDao.deleteInTimeRange(startMillis, endMillis)
        adjustmentDao.deleteInDateRange(startMillis, endMillis)
        return allIds.size
    }

    /**
     * Permanently deletes a single order (and any linked add-ons, stops, events, and observations).
     */
    suspend fun deleteOrderById(offerId: String) {
        val linkedIds = offerDao.getLinkedAddOnIds(listOf(offerId))
        val allIds = (listOf(offerId) + linkedIds).distinct()
        stopDao.deleteForSessions(allIds)
        eventDao.deleteForOffers(allIds)
        observationDao.deleteForOffers(allIds)
        offerDao.deleteByIds(allIds)
    }

    /**
     * Removes any previously stored simulated orders from local storage.
     */
    suspend fun purgeSimulatedOrders(): Int {
        val simIds = offerDao.getSimulatedOfferIds()
        if (simIds.isEmpty()) return 0
        stopDao.deleteForSessions(simIds)
        eventDao.deleteForOffers(simIds)
        observationDao.deleteForOffers(simIds)
        offerDao.deleteByIds(simIds)
        return simIds.size
    }

    fun observeStopsForSession(sessionId: String): Flow<List<DeliveryStopEntity>> =
        stopDao.observeStopsForSession(sessionId)

    suspend fun getStopsForSession(sessionId: String): List<DeliveryStopEntity> =
        stopDao.getStopsForSession(sessionId)

    suspend fun upsertStops(stops: List<DeliveryStopEntity>) = stopDao.upsertAll(stops)
    suspend fun upsertStop(stop: DeliveryStopEntity) = stopDao.upsert(stop)

    suspend fun getSelectedProfileOrDefault(): RuleProfileEntity {
        return profileMutex.withLock {
            ensureDefaultProfilesSeededLocked()
            profileDao.getSelectedProfile()
                ?: profileDao.getAllProfiles().firstOrNull()
                ?: defaultProfiles().first()
        }
    }

    suspend fun getAllProfilesSnapshot(): List<RuleProfileEntity> {
        return profileMutex.withLock {
            ensureDefaultProfilesSeededLocked()
            profileDao.getAllProfiles()
        }
    }

    suspend fun saveProfile(profile: RuleProfileEntity) {
        profileMutex.withLock {
            ensureDefaultProfilesSeededLocked()
            val existing = profileDao.getById(profile.id)
            val authoritativeSelected = existing?.isSelected ?: profile.isSelected
            profileDao.upsert(
                profile.copy(
                    isSelected = authoritativeSelected,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    suspend fun selectProfile(profileId: String) {
        profileMutex.withLock {
            ensureDefaultProfilesSeededLocked()
            if (profileDao.getById(profileId) != null) {
                profileDao.selectProfileAtomically(profileId)
            }
        }
    }

    suspend fun createProfile(name: String, base: RuleProfileEntity? = null): RuleProfileEntity {
        return profileMutex.withLock {
            ensureDefaultProfilesSeededLocked()
            createProfileLocked(name, base)
        }
    }

    private suspend fun createProfileLocked(name: String, base: RuleProfileEntity? = null): RuleProfileEntity {
        val now = System.currentTimeMillis()
        val profile = (base ?: defaultProfiles(now).first()).copy(
            id = "profile_${UUID.randomUUID().toString().take(8)}",
            name = name.trim().ifEmpty { "Custom Profile" },
            isSelected = false,
            createdAt = now,
            updatedAt = now
        )
        profileDao.upsert(profile)
        return profile
    }

    suspend fun duplicateProfile(source: RuleProfileEntity): RuleProfileEntity {
        return profileMutex.withLock {
            ensureDefaultProfilesSeededLocked()
            createProfileLocked("${source.name} Copy", source)
        }
    }

    suspend fun deleteProfile(profile: RuleProfileEntity): Boolean {
        return profileMutex.withLock {
            val all = profileDao.getAllProfiles()
            if (all.size <= 1) return@withLock false
            val existing = all.firstOrNull { it.id == profile.id } ?: return@withLock false
            profileDao.delete(existing)
            if (existing.isSelected) {
                val replacement = all.firstOrNull { it.id != existing.id }
                if (replacement != null) {
                    profileDao.selectProfileAtomically(replacement.id)
                }
            }
            true
        }
    }

    suspend fun addEarningsAdjustment(adjustment: EarningsAdjustmentEntity) {
        adjustmentDao.upsert(adjustment)
    }

    suspend fun getAllAdjustments(): List<EarningsAdjustmentEntity> = adjustmentDao.getAllAdjustments()
    suspend fun deleteAdjustment(id: String) = adjustmentDao.deleteById(id)

    suspend fun recordLifecycleEvent(
        offerId: String,
        anonymousOrderId: String,
        eventType: String,
        details: String = "",
        timestamp: Long = System.currentTimeMillis()
    ) {
        eventDao.insert(
            LifecycleEventEntity(
                offerId = offerId,
                anonymousOrderId = anonymousOrderId,
                eventType = eventType,
                details = details,
                timestamp = timestamp
            )
        )
    }

    fun observeEventsForOffer(offerId: String): Flow<List<LifecycleEventEntity>> =
        eventDao.observeEventsForOffer(offerId)

    suspend fun getEventsForOffer(offerId: String): List<LifecycleEventEntity> =
        eventDao.getEventsForOffer(offerId)

    suspend fun upsertDiagnosticSession(session: DiagnosticSessionEntity) =
        diagnosticDao.upsert(session)

    suspend fun getActiveDiagnosticSession(): DiagnosticSessionEntity? =
        diagnosticDao.getActiveSession()

    suspend fun getAllDiagnosticSessions(): List<DiagnosticSessionEntity> =
        diagnosticDao.getAllSessions()

    suspend fun recordMerchantObservation(observation: MerchantObservationEntity) =
        observationDao.insert(observation)

    suspend fun getAllMerchantObservations(): List<MerchantObservationEntity> =
        observationDao.getAllObservations()

    suspend fun getObservationsForMerchant(locationId: String): List<MerchantObservationEntity> =
        observationDao.getObservationsForMerchant(locationId)

    suspend fun getAllStopsSnapshot(): List<DeliveryStopEntity> = stopDao.getAllStopsSnapshot()

    /**
     * Losslessly merges restored profiles, offers, stops, adjustments, and DAI observations
     * into Room without erasing any existing records that are not part of the backup.
     */
    suspend fun restoreFromBackup(
        profiles: List<RuleProfileEntity>,
        offers: List<OfferEntity>,
        stops: List<DeliveryStopEntity>,
        adjustments: List<EarningsAdjustmentEntity>,
        observations: List<MerchantObservationEntity>
    ) {
        profileMutex.withLock {
            if (profiles.isNotEmpty()) {
                profileDao.upsertAll(profiles)
                val selected = profiles.firstOrNull { it.isSelected } ?: profiles.first()
                profileDao.selectProfileAtomically(selected.id)
            } else {
                ensureDefaultProfilesSeededLocked()
            }
        }
        if (offers.isNotEmpty()) {
            offerDao.upsertAll(offers)
        }
        if (stops.isNotEmpty()) {
            stopDao.upsertAll(stops)
        }
        if (adjustments.isNotEmpty()) {
            adjustmentDao.upsertAll(adjustments)
        }
        if (observations.isNotEmpty()) {
            val existingObsKeys = observationDao.getAllObservations()
                .map { "${it.offerId}|${it.observedAt}|${it.merchantLocationId}" }
                .toHashSet()
            val newObs = observations.filter {
                "${it.offerId}|${it.observedAt}|${it.merchantLocationId}" !in existingObsKeys
            }.map { it.copy(id = 0) }
            if (newObs.isNotEmpty()) {
                observationDao.upsertAll(newObs)
            }
        }
    }
}

