package com.example.dashwise.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.OfferStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface OfferDao {
    @Query("SELECT * FROM offers ORDER BY createdAt DESC")
    fun observeAllOffers(): Flow<List<OfferEntity>>

    @Query("SELECT * FROM offers WHERE isHistoryCleared = 0 AND parentSessionId IS NULL ORDER BY createdAt DESC")
    fun observeVisibleHistoryOffers(): Flow<List<OfferEntity>>

    @Query("SELECT * FROM offers WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): OfferEntity?

    @Query("SELECT * FROM offers WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<OfferEntity?>

    @Query("SELECT * FROM offers ORDER BY createdAt DESC")
    suspend fun getAllOffersSnapshot(): List<OfferEntity>

    @Query("SELECT * FROM offers WHERE fingerprint = :fingerprint AND createdAt >= :sinceEpochMs ORDER BY createdAt DESC LIMIT 1")
    suspend fun findRecentByFingerprint(fingerprint: String, sinceEpochMs: Long): OfferEntity?

    @Query("SELECT * FROM offers WHERE platform = :platform AND createdAt >= :sinceEpochMs ORDER BY createdAt DESC LIMIT 100")
    suspend fun getRecentOffersByPlatform(platform: DeliveryPlatform, sinceEpochMs: Long): List<OfferEntity>

    @Query(
        "SELECT * FROM offers WHERE status IN (:activeStatuses) AND isAddOn = 0 ORDER BY createdAt DESC LIMIT 1"
    )
    fun observeActiveDeliverySession(activeStatuses: List<OfferStatus>): Flow<OfferEntity?>

    @Query(
        "SELECT * FROM offers WHERE status IN (:activeStatuses) AND isAddOn = 0 ORDER BY createdAt DESC LIMIT 1"
    )
    suspend fun getActiveDeliverySession(activeStatuses: List<OfferStatus>): OfferEntity?

    @Query("SELECT * FROM offers WHERE parentSessionId = :parentId ORDER BY createdAt ASC")
    fun observeLinkedAddOns(parentId: String): Flow<List<OfferEntity>>

    @Query("SELECT * FROM offers WHERE parentSessionId = :parentId ORDER BY createdAt ASC")
    suspend fun getLinkedAddOns(parentId: String): List<OfferEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(offer: OfferEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(offers: List<OfferEntity>)

    @Update
    suspend fun update(offer: OfferEntity)

    @Query("UPDATE offers SET isHistoryCleared = 1 WHERE status NOT IN (:activeStatuses)")
    suspend fun markHistoryClearedPreservingFinancials(activeStatuses: List<OfferStatus>)

    @Query("SELECT id FROM offers WHERE COALESCE(completedAt, createdAt) BETWEEN :startMillis AND :endMillis")
    suspend fun getOfferIdsInTimeRange(startMillis: Long, endMillis: Long): List<String>

    @Query("SELECT id FROM offers WHERE parentSessionId IN (:parentIds)")
    suspend fun getLinkedAddOnIds(parentIds: List<String>): List<String>

    @Query("SELECT id FROM offers WHERE isSimulated = 1")
    suspend fun getSimulatedOfferIds(): List<String>

    @Query("DELETE FROM offers WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM offers WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM offers")
    suspend fun deleteAllOffers()
}

@Dao
interface DeliveryStopDao {
    @Query("SELECT * FROM delivery_stops WHERE sessionId = :sessionId ORDER BY stopIndex ASC")
    fun observeStopsForSession(sessionId: String): Flow<List<DeliveryStopEntity>>

    @Query("SELECT * FROM delivery_stops WHERE sessionId = :sessionId ORDER BY stopIndex ASC")
    suspend fun getStopsForSession(sessionId: String): List<DeliveryStopEntity>

    @Query("SELECT * FROM delivery_stops ORDER BY sessionId, stopIndex ASC")
    fun observeAllStops(): Flow<List<DeliveryStopEntity>>

    @Query("SELECT * FROM delivery_stops ORDER BY sessionId, stopIndex ASC")
    suspend fun getAllStopsSnapshot(): List<DeliveryStopEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(stops: List<DeliveryStopEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(stop: DeliveryStopEntity)

    @Update
    suspend fun update(stop: DeliveryStopEntity)

    @Query("DELETE FROM delivery_stops WHERE sessionId = :sessionId")
    suspend fun deleteForSession(sessionId: String)

    @Query("DELETE FROM delivery_stops WHERE sessionId IN (:sessionIds)")
    suspend fun deleteForSessions(sessionIds: List<String>)

    @Query("DELETE FROM delivery_stops")
    suspend fun deleteAllStops()
}

@Dao
interface RuleProfileDao {
    @Query("SELECT * FROM rule_profiles ORDER BY createdAt ASC")
    fun observeAllProfiles(): Flow<List<RuleProfileEntity>>

    @Query("SELECT * FROM rule_profiles ORDER BY createdAt ASC")
    suspend fun getAllProfiles(): List<RuleProfileEntity>

    @Query("SELECT * FROM rule_profiles WHERE isSelected = 1 LIMIT 1")
    fun observeSelectedProfile(): Flow<RuleProfileEntity?>

    @Query("SELECT * FROM rule_profiles WHERE isSelected = 1 LIMIT 1")
    suspend fun getSelectedProfile(): RuleProfileEntity?

    @Query("SELECT * FROM rule_profiles WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): RuleProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: RuleProfileEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(profiles: List<RuleProfileEntity>)

    @Query("UPDATE rule_profiles SET isSelected = CASE WHEN id = :profileId THEN 1 ELSE 0 END")
    suspend fun selectProfile(profileId: String)

    @Query("UPDATE rule_profiles SET isSelected = 0")
    suspend fun clearSelectedProfiles()

    @Query("UPDATE rule_profiles SET isSelected = 1 WHERE id = :profileId")
    suspend fun markProfileSelected(profileId: String)

    @androidx.room.Transaction
    suspend fun selectProfileAtomically(profileId: String) {
        clearSelectedProfiles()
        markProfileSelected(profileId)
    }

    @Delete
    suspend fun delete(profile: RuleProfileEntity)
}

@Dao
interface EarningsAdjustmentDao {
    @Query("SELECT * FROM earnings_adjustments ORDER BY dateEpochMillis DESC, createdAt DESC")
    fun observeAllAdjustments(): Flow<List<EarningsAdjustmentEntity>>

    @Query("SELECT * FROM earnings_adjustments ORDER BY dateEpochMillis DESC, createdAt DESC")
    suspend fun getAllAdjustments(): List<EarningsAdjustmentEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(adjustment: EarningsAdjustmentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(adjustments: List<EarningsAdjustmentEntity>)

    @Query("DELETE FROM earnings_adjustments WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM earnings_adjustments WHERE dateEpochMillis BETWEEN :startMillis AND :endMillis")
    suspend fun deleteInDateRange(startMillis: Long, endMillis: Long)

    @Query("DELETE FROM earnings_adjustments")
    suspend fun deleteAllAdjustments()
}

@Dao
interface LifecycleEventDao {
    @Query("SELECT * FROM lifecycle_events WHERE offerId = :offerId ORDER BY timestamp ASC")
    fun observeEventsForOffer(offerId: String): Flow<List<LifecycleEventEntity>>

    @Query("SELECT * FROM lifecycle_events WHERE offerId = :offerId ORDER BY timestamp ASC")
    suspend fun getEventsForOffer(offerId: String): List<LifecycleEventEntity>

    @Query("SELECT * FROM lifecycle_events ORDER BY timestamp DESC LIMIT :limit")
    fun observeRecentEvents(limit: Int = 100): Flow<List<LifecycleEventEntity>>

    @Insert
    suspend fun insert(event: LifecycleEventEntity)

    @Query("DELETE FROM lifecycle_events WHERE offerId = :offerId")
    suspend fun deleteForOffer(offerId: String)

    @Query("DELETE FROM lifecycle_events WHERE offerId IN (:offerIds)")
    suspend fun deleteForOffers(offerIds: List<String>)

    @Query("DELETE FROM lifecycle_events")
    suspend fun deleteAllEvents()
}

@Dao
interface DiagnosticSessionDao {
    @Query("SELECT * FROM diagnostic_sessions ORDER BY startedAt DESC")
    fun observeAllSessions(): Flow<List<DiagnosticSessionEntity>>

    @Query("SELECT * FROM diagnostic_sessions ORDER BY startedAt DESC")
    suspend fun getAllSessions(): List<DiagnosticSessionEntity>

    @Query("SELECT * FROM diagnostic_sessions WHERE endedAt IS NULL ORDER BY startedAt DESC LIMIT 1")
    fun observeActiveSession(): Flow<DiagnosticSessionEntity?>

    @Query("SELECT * FROM diagnostic_sessions WHERE endedAt IS NULL ORDER BY startedAt DESC LIMIT 1")
    suspend fun getActiveSession(): DiagnosticSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: DiagnosticSessionEntity)
}

@Dao
interface MerchantObservationDao {
    @Query("SELECT * FROM merchant_observations ORDER BY observedAt DESC")
    fun observeAllObservations(): Flow<List<MerchantObservationEntity>>

    @Query("SELECT * FROM merchant_observations ORDER BY observedAt DESC")
    suspend fun getAllObservations(): List<MerchantObservationEntity>

    @Query("SELECT * FROM merchant_observations WHERE merchantLocationId = :locationId ORDER BY observedAt DESC")
    suspend fun getObservationsForMerchant(locationId: String): List<MerchantObservationEntity>

    @Insert
    suspend fun insert(observation: MerchantObservationEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(observations: List<MerchantObservationEntity>)

    @Query("DELETE FROM merchant_observations WHERE offerId = :offerId")
    suspend fun deleteForOffer(offerId: String)

    @Query("DELETE FROM merchant_observations WHERE offerId IN (:offerIds)")
    suspend fun deleteForOffers(offerIds: List<String>)

    @Query("DELETE FROM merchant_observations WHERE observedAt BETWEEN :startMillis AND :endMillis")
    suspend fun deleteInTimeRange(startMillis: Long, endMillis: Long)

    @Query("DELETE FROM merchant_observations")
    suspend fun deleteAllObservations()
}
