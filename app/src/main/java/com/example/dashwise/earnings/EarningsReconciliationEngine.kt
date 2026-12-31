package com.example.dashwise.earnings

import com.example.dashwise.data.db.DeliveryStopEntity
import com.example.dashwise.data.db.EarningsAdjustmentEntity
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.ReportDateRange
import com.example.dashwise.model.StopStatus
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

data class EarningsSummaryReport(
    val grossEarnings: Double,
    val verifiedFinalEarnings: Double,
    val manualAdjustmentsTotal: Double,
    val estimatedVehicleExpenses: Double,
    val estimatedNetEarnings: Double,
    val totalMileage: Double,
    val averageDollarsPerMile: Double,
    val actualHourlyEarnings: Double,
    val activeWorkingMinutes: Int,
    val completedDeliveries: Int,
    val averagePayout: Double,
    val acceptedOrders: Int,
    val declinedOrders: Int,
    val canceledOrders: Int,
    val unverifiedOutcomes: Int,
    val additionalTipsTotal: Double
)

data class TipReconciliationResult(
    val updatedOffer: OfferEntity,
    val applied: Boolean,
    val duplicatePrevented: Boolean
)

/**
 * Reconciles verified payouts, hidden/increased payouts, additional tips (idempotently),
 * manual adjustments (without double-counting), and builds business & tax CSV exports.
 *
 * CRITICAL INVARIANT: Linked accepted add-ons (isAddOn && parentSessionId != null) are already
 * merged into their parent session's combined payout/mileage — they are excluded from ledger
 * sums to guarantee zero double-counting!
 */
class EarningsReconciliationEngine {

    fun reconcileFinalPayout(
        offer: OfferEntity,
        verifiedFinalPayout: Double,
        now: Long = System.currentTimeMillis()
    ): OfferEntity {
        val safeFinal = verifiedFinalPayout.coerceAtLeast(0.0)
        val hiddenIncrease = (safeFinal - offer.offeredPayout).coerceAtLeast(0.0)
        val noteAddition = if (hiddenIncrease > 0.01) {
            "Verified final payout increased by +$${String.format(Locale.US, "%.2f", hiddenIncrease)}"
        } else {
            ""
        }
        val combinedNotes = listOf(offer.notes, noteAddition).filter { it.isNotBlank() }.joinToString(" | ")
        return offer.copy(
            verifiedFinalPayout = safeFinal,
            status = OfferStatus.EARNINGS_RECONCILED,
            completedAt = offer.completedAt ?: now,
            notes = combinedNotes
        )
    }

    /**
     * Applies an additional post-delivery tip with strict idempotency key checking
     * to prevent duplicate tip credits on repeated screen readings or notifications.
     */
    fun applyAdditionalTip(
        offer: OfferEntity,
        tipAmount: Double,
        idempotencyKey: String
    ): TipReconciliationResult {
        if (tipAmount <= 0.0 || idempotencyKey.isBlank()) {
            return TipReconciliationResult(offer, applied = false, duplicatePrevented = false)
        }
        val existingKeys = offer.tipIdempotencyKeys
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableSet()

        if (idempotencyKey in existingKeys) {
            return TipReconciliationResult(
                updatedOffer = offer,
                applied = false,
                duplicatePrevented = true
            )
        }

        existingKeys.add(idempotencyKey)
        val updated = offer.copy(
            additionalTip = offer.additionalTip + tipAmount,
            tipIdempotencyKeys = existingKeys.joinToString(","),
            status = if (offer.status == OfferStatus.COMPLETED) OfferStatus.EARNINGS_RECONCILED else offer.status
        )
        return TipReconciliationResult(
            updatedOffer = updated,
            applied = true,
            duplicatePrevented = false
        )
    }

    fun createManualAdjustment(
        amount: Double,
        reason: String,
        merchantName: String? = null,
        dateEpochMillis: Long = System.currentTimeMillis()
    ): EarningsAdjustmentEntity {
        return EarningsAdjustmentEntity(
            id = "adj_${UUID.randomUUID().toString().take(8)}",
            amount = amount,
            dateEpochMillis = dateEpochMillis,
            merchantName = merchantName?.trim()?.ifEmpty { null },
            reason = reason.trim().ifEmpty { "Manual earnings adjustment" },
            reconciledOfferId = null,
            createdAt = System.currentTimeMillis()
        )
    }

    /**
     * Reconciles a newly recognized offer against an existing manual adjustment for the same
     * merchant/day so earnings are never double-counted.
     */
    fun linkManualAdjustmentToRecognizedOffer(
        adjustment: EarningsAdjustmentEntity,
        recognizedOfferId: String
    ): EarningsAdjustmentEntity {
        return adjustment.copy(reconciledOfferId = recognizedOfferId)
    }

    fun computeLocalDayKey(
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
        return "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.DAY_OF_YEAR)}-${timeZone.id}"
    }

    fun millisUntilNextLocalMidnight(
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        val nextMidnight = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMillis
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 250)
        }.timeInMillis
        return (nextMidnight - nowMillis).coerceAtLeast(1_000L)
    }

    fun computeDateBounds(
        range: ReportDateRange,
        nowMillis: Long = System.currentTimeMillis(),
        customStartMillis: Long? = null,
        customEndMillis: Long? = null,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Pair<Long, Long> {
        if (range == ReportDateRange.CUSTOM && customStartMillis != null && customEndMillis != null) {
            return minOf(customStartMillis, customEndMillis) to maxOf(customStartMillis, customEndMillis)
        }
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
        fun startOfDay(c: Calendar): Long = (c.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        fun endOfDay(c: Calendar): Long = (c.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
            set(Calendar.MILLISECOND, 999)
        }.timeInMillis

        return when (range) {
            ReportDateRange.TODAY -> startOfDay(cal) to endOfDay(cal)
            ReportDateRange.YESTERDAY -> {
                val y = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
                startOfDay(y) to endOfDay(y)
            }
            ReportDateRange.THIS_WEEK -> {
                val start = (cal.clone() as Calendar).apply { set(Calendar.DAY_OF_WEEK, firstDayOfWeek) }
                startOfDay(start) to endOfDay(cal)
            }
            ReportDateRange.LAST_WEEK -> {
                val end = (cal.clone() as Calendar).apply {
                    set(Calendar.DAY_OF_WEEK, firstDayOfWeek)
                    add(Calendar.DAY_OF_YEAR, -1)
                }
                val start = (end.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -6) }
                startOfDay(start) to endOfDay(end)
            }
            ReportDateRange.THIS_MONTH -> {
                val start = (cal.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, 1) }
                startOfDay(start) to endOfDay(cal)
            }
            ReportDateRange.LAST_MONTH -> {
                val lastMonth = (cal.clone() as Calendar).apply { add(Calendar.MONTH, -1) }
                val start = (lastMonth.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, 1) }
                val end = (lastMonth.clone() as Calendar).apply {
                    set(Calendar.DAY_OF_MONTH, getActualMaximum(Calendar.DAY_OF_MONTH))
                }
                startOfDay(start) to endOfDay(end)
            }
            ReportDateRange.THIS_YEAR -> {
                val start = (cal.clone() as Calendar).apply { set(Calendar.DAY_OF_YEAR, 1) }
                startOfDay(start) to endOfDay(cal)
            }
            ReportDateRange.CUSTOM -> startOfDay(cal) to endOfDay(cal)
        }
    }

    fun calculateReport(
        allOffers: List<OfferEntity>,
        allAdjustments: List<EarningsAdjustmentEntity>,
        startMillis: Long,
        endMillis: Long,
        vehicleExpensePerMile: Double = 0.35,
        includeSimulated: Boolean = true,
        gasPricePerGallon: Double? = null,
        vehicleMpg: Double? = null,
        returnTravelPercent: Double = 0.0,
        allStops: List<DeliveryStopEntity> = emptyList()
    ): EarningsSummaryReport {
        // Primary ledger excludes linked accepted add-ons (already merged into parent session)
        val inRangeOffers = allOffers.filter { offer ->
            val ts = offer.completedAt ?: offer.createdAt
            ts in startMillis..endMillis &&
                (includeSimulated || !offer.isSimulated) &&
                !(offer.isAddOn && offer.parentSessionId != null)
        }

        val completed = inRangeOffers.filter { it.status.isCompletedOrReconciled() }
        val accepted = inRangeOffers.count {
            it.status.isActiveDelivery() || it.status.isCompletedOrReconciled()
        }
        val declined = inRangeOffers.count { it.status == OfferStatus.DECLINED }
        val canceled = inRangeOffers.count { it.status == OfferStatus.CANCELED }
        val unverified = inRangeOffers.count {
            it.status == OfferStatus.OUTCOME_UNKNOWN || it.status == OfferStatus.NEEDS_REVIEW
        }

        // Unreconciled manual adjustments in range (skip those already reconciled to a captured offer!)
        val activeAdjustments = allAdjustments.filter { adj ->
            adj.dateEpochMillis in startMillis..endMillis && adj.reconciledOfferId == null
        }
        val adjustmentsTotal = activeAdjustments.sumOf { it.amount }

        val completedOfferGross = completed.sumOf { it.effectivePayout }
        val verifiedFinalOnly = completed.sumOf { (it.verifiedFinalPayout ?: 0.0) + it.additionalTip }
        val grossTotal = completedOfferGross + adjustmentsTotal

        val totalMileage = completed.sumOf { it.effectiveMileage }
        val effectiveMileageWithReturn = totalMileage * (1.0 + returnTravelPercent.coerceAtLeast(0.0) / 100.0)
        val estimatedExpenses = if (gasPricePerGallon != null && vehicleMpg != null && vehicleMpg > 0.0) {
            (effectiveMileageWithReturn / vehicleMpg) * gasPricePerGallon.coerceAtLeast(0.0)
        } else {
            totalMileage * vehicleExpensePerMile
        }
        val estimatedNet = grossTotal - estimatedExpenses

        val stopsBySession = if (allStops.isNotEmpty()) allStops.groupBy { it.sessionId } else emptyMap()
        val completedDeliveriesCount = completed.sumOf { offer ->
            val sessionStops = stopsBySession[offer.id]
            if (!sessionStops.isNullOrEmpty()) {
                val deliveredStops = sessionStops.count { it.status == StopStatus.DELIVERED }
                if (deliveredStops > 0) deliveredStops else offer.dropoffCount.coerceAtLeast(1)
            } else {
                offer.dropoffCount.coerceAtLeast(1)
            }
        }
        val activeMinutes = completed.sumOf { it.actualMinutes ?: it.estimatedMinutes }
        val additionalTips = completed.sumOf { it.additionalTip }

        val avgDpm = if (totalMileage > 0.0) grossTotal / totalMileage else 0.0
        val actualHourly = if (activeMinutes > 0) (grossTotal / activeMinutes) * 60.0 else 0.0
        val avgPayout = if (completed.isNotEmpty()) completedOfferGross / completed.size else 0.0

        return EarningsSummaryReport(
            grossEarnings = grossTotal,
            verifiedFinalEarnings = verifiedFinalOnly,
            manualAdjustmentsTotal = adjustmentsTotal,
            estimatedVehicleExpenses = estimatedExpenses,
            estimatedNetEarnings = estimatedNet,
            totalMileage = totalMileage,
            averageDollarsPerMile = avgDpm,
            actualHourlyEarnings = actualHourly,
            activeWorkingMinutes = activeMinutes,
            completedDeliveries = completedDeliveriesCount,
            averagePayout = avgPayout,
            acceptedOrders = accepted,
            declinedOrders = declined,
            canceledOrders = canceled,
            unverifiedOutcomes = unverified,
            additionalTipsTotal = additionalTips
        )
    }

    fun exportToCsv(
        offers: List<OfferEntity>,
        adjustments: List<EarningsAdjustmentEntity>,
        vehicleExpensePerMile: Double = 0.35
    ): String {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val sb = StringBuilder()
        sb.appendLine(
            "RecordType,AnonymousID,DateTime,Platform,Merchant,Status,Deliveries,OfferedPayout,VerifiedFinalPayout,AdditionalTip,TotalGrossPayout,Mileage,EstimatedVehicleExpense,EstimatedNetEarnings,SmartRating,Notes"
        )

        offers.filter { !(it.isAddOn && it.parentSessionId != null) }.forEach { offer ->
            val gross = if (offer.status.isCompletedOrReconciled()) offer.effectivePayout else 0.0
            val miles = if (offer.status.isCompletedOrReconciled()) offer.effectiveMileage else offer.listedMileage
            val expense = if (offer.status.isCompletedOrReconciled()) miles * vehicleExpensePerMile else 0.0
            val net = if (offer.status.isCompletedOrReconciled()) gross - expense else 0.0
            sb.appendLine(
                listOf(
                    "ORDER",
                    offer.anonymousOrderId,
                    dateFmt.format(Date(offer.completedAt ?: offer.createdAt)),
                    offer.platform.displayName,
                    csvEscape(offer.merchantName),
                    offer.status.label,
                    offer.dropoffCount.toString(),
                    formatMoney(offer.offeredPayout),
                    offer.verifiedFinalPayout?.let { formatMoney(it) } ?: "",
                    formatMoney(offer.additionalTip),
                    formatMoney(gross),
                    String.format(Locale.US, "%.2f", miles),
                    formatMoney(expense),
                    formatMoney(net),
                    offer.smartRating.toString(),
                    csvEscape(offer.notes)
                ).joinToString(",")
            )
        }

        adjustments.forEach { adj ->
            sb.appendLine(
                listOf(
                    if (adj.reconciledOfferId == null) "MANUAL_ADJUSTMENT" else "RECONCILED_ADJUSTMENT",
                    adj.id,
                    dateFmt.format(Date(adj.dateEpochMillis)),
                    "Manual",
                    csvEscape(adj.merchantName ?: "Adjustment"),
                    if (adj.reconciledOfferId == null) "Active" else "Reconciled",
                    "0",
                    "",
                    formatMoney(adj.amount),
                    "0.00",
                    formatMoney(if (adj.reconciledOfferId == null) adj.amount else 0.0),
                    "0.00",
                    "0.00",
                    formatMoney(if (adj.reconciledOfferId == null) adj.amount else 0.0),
                    "",
                    csvEscape(adj.reason)
                ).joinToString(",")
            )
        }
        return sb.toString()
    }

    private fun formatMoney(v: Double): String = String.format(Locale.US, "%.2f", v)

    private fun csvEscape(raw: String): String {
        val cleaned = raw.replace("\"", "\"\"")
        return if (cleaned.contains(",") || cleaned.contains("\n") || cleaned.contains("\"")) {
            "\"$cleaned\""
        } else {
            cleaned
        }
    }
}
