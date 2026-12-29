package com.example.dashwise.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.DeliveryWorkflowType
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.RatingCategory
import com.example.dashwise.model.StopStatus

@Entity(
    tableName = "offers",
    indices = [
        Index(value = ["fingerprint"]),
        Index(value = ["parentSessionId"]),
        Index(value = ["createdAt"])
    ]
)
data class OfferEntity(
    @PrimaryKey val id: String,
    val anonymousOrderId: String,
    val fingerprint: String,
    val platform: DeliveryPlatform,
    val merchantName: String,
    val merchantLocationId: String,
    val offeredPayout: Double,
    val verifiedFinalPayout: Double? = null,
    val additionalTip: Double = 0.0,
    val tipIdempotencyKeys: String = "",
    val listedMileage: Double,
    val actualMileage: Double? = null,
    val estimatedMinutes: Int,
    val actualMinutes: Int? = null,
    val pickupCount: Int = 1,
    val dropoffCount: Int = 1,
    val isShopping: Boolean = false,
    val shoppingItemCount: Int = 0,
    val shoppingUnitCount: Int = 0,
    val isStacked: Boolean = false,
    val isAddOn: Boolean = false,
    val parentSessionId: String? = null,
    val isMixedStack: Boolean = false,
    val smartRating: Int,
    val ratingCategory: RatingCategory,
    val dollarsPerMile: Double,
    val estimatedHourly: Double,
    val estimatedExpense: Double,
    val estimatedProfit: Double,
    val status: OfferStatus,
    val workflowType: DeliveryWorkflowType = DeliveryWorkflowType.STANDARD,
    val requirementsCsv: String = "",
    val potentialAdditionalTip: Boolean = false,
    val isHeavyItem: Boolean = false,
    val isSimulated: Boolean = false,
    val isHistoryCleared: Boolean = false,
    val notes: String = "",
    val createdAt: Long,
    val decisionRequestedAt: Long? = null,
    val nativeTapDispatchedAt: Long? = null,
    val confirmationDispatchedAt: Long? = null,
    val outcomeVerifiedAt: Long? = null,
    val arrivedAtMerchantAt: Long? = null,
    val pickedUpAt: Long? = null,
    val completedAt: Long? = null,
    val merchantWaitSeconds: Int? = null
) {
    val effectivePayout: Double
        get() = (verifiedFinalPayout ?: offeredPayout) + additionalTip

    val effectiveMileage: Double
        get() = actualMileage ?: listedMileage
}

@Entity(
    tableName = "delivery_stops",
    indices = [Index(value = ["sessionId"])]
)
data class DeliveryStopEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val stopIndex: Int,
    val merchantName: String,
    val customerLabel: String,
    val isShoppingStop: Boolean = false,
    val shoppingItemCount: Int = 0,
    val workflowType: DeliveryWorkflowType = DeliveryWorkflowType.STANDARD,
    val status: StopStatus = StopStatus.PENDING,
    val evidenceKey: String? = null,
    val completedAt: Long? = null,
    val sourceOfferId: String
)

@Entity(tableName = "rule_profiles")
data class RuleProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    val isSelected: Boolean = false,
    val useCustomRules: Boolean = false,
    val autoAcceptEnabled: Boolean = false,
    val autoDeclineEnabled: Boolean = false,
    // Smart Rating Engine factory defaults (Step 1)
    val deliveryMinPayout: Double = 7.00,
    val deliveryTargetDollarsPerMile: Double = 2.00,
    val deliveryTargetHourly: Double = 20.00,
    val deliveryIdealDistance: Double = 5.0,
    val deliveryMaxDistance: Double = 15.0,
    val deliveryIdealDuration: Int = 20,
    val deliveryMaxDuration: Int = 60,
    val deliveryMaxPickups: Int = 2,
    val deliveryMaxDropoffs: Int = 2,
    val deliveryMinSmartRating: Int = 70,
    val vehicleExpensePerMile: Double = 0.35,
    val returnTravelAdjustmentPercent: Double = 70.0,
    val returnTravelSpeedMph: Double = 25.0,
    val vehicleMpg: Double = 22.0,
    val gasPricePerGallon: Double = 3.41,
    val fareBenchmark: Double = 7.00,
    val autoAcceptMinScore: Int = 80,
    val autoDeclineBelowScore: Int = 70,
    // Shopping model & protections (Steps 1, 7, 8, 9)
    val shoppingMinPayout: Double = 7.00,
    val shoppingTargetHourly: Double = 20.00,
    val shoppingTargetDollarsPerMile: Double = 2.00,
    val shoppingIdealMileage: Double = 5.0,
    val shoppingMaxMileage: Double = 15.0,
    val shoppingIdealItemCount: Int = 5,
    val shoppingMaxItemCount: Int = 30,
    val shoppingMaxUnitCount: Int = 50,
    val shoppingMaxDuration: Int = 45,
    val shoppingMinutesPerUniqueItem: Double = 2.0,
    val shoppingMinutesPerAdditionalUnit: Double = 0.5,
    val shoppingCheckoutMinutes: Double = 5.0,
    val quickShoppingProtectionEnabled: Boolean = true,
    val heavyItemPenaltyPoints: Int = 10,
    // Custom rating balance (Step 19 — disabled by default, weights always sum to 100)
    val customRatingBalanceEnabled: Boolean = false,
    val deliveryWeightHourly: Int = 35,
    val deliveryWeightMileage: Int = 40,
    val deliveryWeightPayout: Int = 20,
    val deliveryWeightFuel: Int = 5,
    val shoppingWeightItems: Int = 35,
    val shoppingWeightHourly: Int = 25,
    val shoppingWeightMileage: Int = 20,
    val shoppingWeightPayout: Int = 10,
    val shoppingWeightEfficiency: Int = 5,
    val shoppingWeightFuel: Int = 5,
    // Optional custom filters (Step 16 — null/blank = disabled)
    val filterMinPayout: Double? = null,
    val filterMinEffectiveHourly: Double? = null,
    val filterMinEffectiveDpm: Double? = null,
    val filterMaxListedDistance: Double? = null,
    val filterMaxListedDuration: Int? = null,
    val filterMaxShoppingItems: Int? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    /** Effective mileage target automatically adjusts when return % changes (Step 2). */
    val effectiveMileageTarget: Double
        get() = deliveryTargetDollarsPerMile / (1.0 + returnTravelAdjustmentPercent.coerceAtLeast(0.0) / 100.0)

    /** Effective fuel cost per mile derived from gas price and vehicle MPG (Step 3). */
    val fuelCostPerMile: Double
        get() = gasPricePerGallon.coerceAtLeast(0.0) / vehicleMpg.coerceAtLeast(1.0)
}

@Entity(
    tableName = "earnings_adjustments",
    indices = [Index(value = ["dateEpochMillis"])]
)
data class EarningsAdjustmentEntity(
    @PrimaryKey val id: String,
    val amount: Double,
    val dateEpochMillis: Long,
    val merchantName: String? = null,
    val reason: String,
    val reconciledOfferId: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "lifecycle_events",
    indices = [Index(value = ["offerId"]), Index(value = ["timestamp"])]
)
data class LifecycleEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val offerId: String,
    val anonymousOrderId: String,
    val eventType: String,
    val details: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "diagnostic_sessions")
data class DiagnosticSessionEntity(
    @PrimaryKey val id: String,
    val startedAt: Long,
    val endedAt: Long? = null,
    val appVersion: String,
    val deviceModel: String,
    val uniqueSignals: Int = 0,
    val recognizedOffers: Int = 0,
    val offersWithOverlays: Int = 0,
    val unverifiedSignals: Int = 0,
    val recoveredOcrReadings: Int = 0,
    val missingFieldsCount: Int = 0,
    val payoutHolds: Int = 0,
    val mileageHolds: Int = 0,
    val automationRequests: Int = 0,
    val nativeDispatches: Int = 0,
    val verifiedAccepts: Int = 0,
    val verifiedDeclines: Int = 0,
    val preTapTimeouts: Int = 0,
    val completionFailures: Int = 0,
    val singleCompletionSuccess: Int = 0,
    val stackedCompletionSuccess: Int = 0,
    val addonCaptureSuccess: Int = 0,
    val additionalTipReconciliations: Int = 0,
    val avgScreenshotLatencyMs: Long = 0,
    val maxScreenshotLatencyMs: Long = 0,
    val avgBitmapLatencyMs: Long = 0,
    val maxBitmapLatencyMs: Long = 0,
    val avgOcrLatencyMs: Long = 0,
    val maxOcrLatencyMs: Long = 0,
    val avgParsingLatencyMs: Long = 0,
    val maxParsingLatencyMs: Long = 0,
    val avgCommitLatencyMs: Long = 0,
    val maxCommitLatencyMs: Long = 0,
    val memoryUsageMb: Double = 0.0,
    val cpuUsagePercent: Double = 0.0,
    val batteryPercent: Int = 100,
    val serviceErrors: Int = 0
)

@Entity(
    tableName = "merchant_observations",
    indices = [Index(value = ["merchantLocationId"]), Index(value = ["observedAt"])]
)
data class MerchantObservationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val offerId: String,
    val merchantName: String,
    val merchantLocationId: String,
    val zoneId: String = "Primary Zone",
    val dayOfWeek: Int,
    val hourOfDay: Int,
    val waitSeconds: Int,
    val isShopping: Boolean,
    val shoppingItems: Int = 0,
    val estimatedMinutes: Int,
    val actualMinutes: Int,
    val offeredPayout: Double,
    val finalPayout: Double,
    val listedMileage: Double,
    val actualMileage: Double? = null,
    val observedAt: Long = System.currentTimeMillis()
)
