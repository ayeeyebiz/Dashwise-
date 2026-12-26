package com.example.dashwise.intelligence

import com.example.dashwise.data.db.MerchantObservationEntity
import com.example.dashwise.data.db.OfferEntity
import java.util.Calendar
import java.util.Locale
import kotlin.math.exp

data class MerchantPerformanceStat(
    val merchantLocationId: String,
    val merchantName: String,
    val sampleCount: Int,
    val averageWaitMinutes: Double,
    val averageDurationBiasMinutes: Double,
    val expectedHourly: Double,
    val actualHourly: Double,
    val confidence: Double, // 0.0 - 1.0 based on sample size & recency
    val profitabilityRank: Int
)

data class TimeWindowPerformance(
    val label: String,
    val hourStart: Int,
    val hourEnd: Int,
    val sampleCount: Int,
    val actualHourly: Double,
    val averagePayout: Double,
    val confidence: Double
)

data class DayOfWeekPerformance(
    val dayOfWeek: Int,
    val dayName: String,
    val sampleCount: Int,
    val actualHourly: Double,
    val confidence: Double
)

data class ZoneClusterSummary(
    val zoneId: String,
    val sampleCount: Int,
    val actualHourly: Double,
    val averageDollarsPerMile: Double,
    val topMerchant: String
)

data class DaiRecommendation(
    val title: String,
    val detail: String,
    val sampleCount: Int,
    val confidencePercent: Int
)

data class DaiInsightsSnapshot(
    val totalVerifiedObservations: Int,
    val adaptiveRatingEligible: Boolean,
    val minObservationsForAdaptive: Int,
    val merchantRankings: List<MerchantPerformanceStat>,
    val bestTimeWindows: List<TimeWindowPerformance>,
    val bestDaysOfWeek: List<DayOfWeekPerformance>,
    val zoneClusters: List<ZoneClusterSummary>,
    val expectedOverallHourly: Double,
    val actualOverallHourly: Double,
    val deliveryEfficiencyHourly: Double,
    val shoppingEfficiencyHourly: Double,
    val shoppingSecondsPerItem: Double?,
    val averageReturnTravelRatio: Double?,
    val recommendations: List<DaiRecommendation>,
    val hasSufficientDataForForecast: Boolean
)

/**
 * DashWise Adaptive Intelligence (DAI) — 100% local, deterministic, privacy-preserving learning engine.
 * - Starts in Observation Mode (learns without altering automation rules).
 * - Computes recency-weighted merchant wait stats & duration bias without double-counting platform estimates.
 * - Refuses to fabricate demand forecasts or recommendations when historical evidence is insufficient.
 * - Optional Adaptive Rating delta NEVER overrides driver hard limits.
 */
class AdaptiveIntelligenceEngine {

    companion object {
        const val MIN_OBSERVATIONS_FOR_MERCHANT_ADAPTATION = 3
        const val MIN_TOTAL_OBSERVATIONS_FOR_ADAPTIVE_MODE = 5
        private const val RECENCY_HALF_LIFE_DAYS = 21.0
        private const val DAY_MS = 86_400_000.0
    }

    fun buildObservationFromCompletedOffer(
        offer: OfferEntity,
        zoneId: String = "Primary Zone",
        now: Long = System.currentTimeMillis()
    ): MerchantObservationEntity? {
        if (!offer.status.isCompletedOrReconciled()) return null
        val completedTs = offer.completedAt ?: now
        val cal = Calendar.getInstance().apply { timeInMillis = completedTs }
        val actualMins = (offer.actualMinutes ?: offer.estimatedMinutes).coerceAtLeast(1)
        return MerchantObservationEntity(
            offerId = offer.id,
            merchantName = offer.merchantName,
            merchantLocationId = offer.merchantLocationId,
            zoneId = zoneId,
            dayOfWeek = cal.get(Calendar.DAY_OF_WEEK),
            hourOfDay = cal.get(Calendar.HOUR_OF_DAY),
            waitSeconds = (offer.merchantWaitSeconds ?: 0).coerceAtLeast(0),
            isShopping = offer.isShopping,
            shoppingItems = offer.shoppingItemCount,
            estimatedMinutes = offer.estimatedMinutes.coerceAtLeast(1),
            actualMinutes = actualMins,
            offeredPayout = offer.offeredPayout,
            finalPayout = offer.effectivePayout,
            listedMileage = offer.listedMileage,
            actualMileage = offer.actualMileage,
            observedAt = completedTs
        )
    }

    /**
     * Computes an adaptive duration delta (in minutes) for a merchant location.
     * Uses observed (actualMinutes - estimatedMinutes) rather than raw wait time so we
     * NEVER double-count wait time already baked into DoorDash's own duration estimate!
     */
    fun computeAdaptiveDurationDeltaMinutes(
        merchantLocationId: String,
        observations: List<MerchantObservationEntity>,
        now: Long = System.currentTimeMillis()
    ): Pair<Double, Double> {
        val matching = observations.filter { it.merchantLocationId == merchantLocationId }
        if (matching.size < MIN_OBSERVATIONS_FOR_MERCHANT_ADAPTATION) {
            return 0.0 to 0.0
        }

        var weightedBiasSum = 0.0
        var weightTotal = 0.0
        for (obs in matching) {
            val ageDays = ((now - obs.observedAt).coerceAtLeast(0L)) / DAY_MS
            val recencyWeight = exp(-ageDays / RECENCY_HALF_LIFE_DAYS)
            val biasMinutes = (obs.actualMinutes - obs.estimatedMinutes).toDouble()
            weightedBiasSum += biasMinutes * recencyWeight
            weightTotal += recencyWeight
        }

        if (weightTotal <= 0.0) return 0.0 to 0.0
        val rawBias = weightedBiasSum / weightTotal
        val confidence = computeConfidence(matching.size, weightTotal)
        // Shrink adjustment by confidence and clamp to avoid wild swings
        val delta = (rawBias * confidence).coerceIn(-10.0, 20.0)
        return delta to confidence
    }

    fun analyze(
        observations: List<MerchantObservationEntity>,
        predictiveEnabled: Boolean = true,
        now: Long = System.currentTimeMillis()
    ): DaiInsightsSnapshot {
        val total = observations.size
        val eligible = total >= MIN_TOTAL_OBSERVATIONS_FOR_ADAPTIVE_MODE

        if (observations.isEmpty()) {
            return DaiInsightsSnapshot(
                totalVerifiedObservations = 0,
                adaptiveRatingEligible = false,
                minObservationsForAdaptive = MIN_TOTAL_OBSERVATIONS_FOR_ADAPTIVE_MODE,
                merchantRankings = emptyList(),
                bestTimeWindows = emptyList(),
                bestDaysOfWeek = emptyList(),
                zoneClusters = emptyList(),
                expectedOverallHourly = 0.0,
                actualOverallHourly = 0.0,
                deliveryEfficiencyHourly = 0.0,
                shoppingEfficiencyHourly = 0.0,
                shoppingSecondsPerItem = null,
                averageReturnTravelRatio = null,
                recommendations = emptyList(),
                hasSufficientDataForForecast = false
            )
        }

        // Merchant rankings
        val merchantStats = observations
            .groupBy { it.merchantLocationId }
            .map { (locId, group) ->
                val name = group.first().merchantName
                val avgWaitMins = group.map { it.waitSeconds / 60.0 }.average()
                val avgBias = group.map { (it.actualMinutes - it.estimatedMinutes).toDouble() }.average()
                val totalEstMins = group.sumOf { it.estimatedMinutes }.coerceAtLeast(1)
                val totalActMins = group.sumOf { it.actualMinutes }.coerceAtLeast(1)
                val expectedHourly = (group.sumOf { it.offeredPayout } / totalEstMins) * 60.0
                val actualHourly = (group.sumOf { it.finalPayout } / totalActMins) * 60.0
                val recencyWeightSum = group.sumOf { obs ->
                    val ageDays = ((now - obs.observedAt).coerceAtLeast(0L)) / DAY_MS
                    exp(-ageDays / RECENCY_HALF_LIFE_DAYS)
                }
                MerchantPerformanceStat(
                    merchantLocationId = locId,
                    merchantName = name,
                    sampleCount = group.size,
                    averageWaitMinutes = avgWaitMins,
                    averageDurationBiasMinutes = avgBias,
                    expectedHourly = expectedHourly,
                    actualHourly = actualHourly,
                    confidence = computeConfidence(group.size, recencyWeightSum),
                    profitabilityRank = 0
                )
            }
            .sortedByDescending { it.actualHourly }
            .mapIndexed { idx, stat -> stat.copy(profitabilityRank = idx + 1) }

        // Time windows (Breakfast 6-10, Lunch 11-14, Afternoon 15-16, Dinner 17-21, Late Night 22-5)
        val windows = listOf(
            Triple("Breakfast (6a–10a)", 6, 10),
            Triple("Lunch Rush (11a–2p)", 11, 14),
            Triple("Afternoon (3p–4p)", 15, 16),
            Triple("Dinner Rush (5p–9p)", 17, 21),
            Triple("Late Night (10p–5a)", 22, 5)
        )
        val windowStats = windows.mapNotNull { (label, startH, endH) ->
            val matching = observations.filter { obs ->
                if (startH <= endH) obs.hourOfDay in startH..endH
                else obs.hourOfDay >= startH || obs.hourOfDay <= endH
            }
            if (matching.isEmpty()) return@mapNotNull null
            val mins = matching.sumOf { it.actualMinutes }.coerceAtLeast(1)
            val hourly = (matching.sumOf { it.finalPayout } / mins) * 60.0
            val avgPay = matching.map { it.finalPayout }.average()
            TimeWindowPerformance(
                label = label,
                hourStart = startH,
                hourEnd = endH,
                sampleCount = matching.size,
                actualHourly = hourly,
                averagePayout = avgPay,
                confidence = computeConfidence(matching.size, matching.size.toDouble())
            )
        }.sortedByDescending { it.actualHourly }

        // Day of week performance
        val dayNames = mapOf(
            Calendar.SUNDAY to "Sun",
            Calendar.MONDAY to "Mon",
            Calendar.TUESDAY to "Tue",
            Calendar.WEDNESDAY to "Wed",
            Calendar.THURSDAY to "Thu",
            Calendar.FRIDAY to "Fri",
            Calendar.SATURDAY to "Sat"
        )
        val dayStats = observations
            .groupBy { it.dayOfWeek }
            .map { (day, group) ->
                val mins = group.sumOf { it.actualMinutes }.coerceAtLeast(1)
                val hourly = (group.sumOf { it.finalPayout } / mins) * 60.0
                DayOfWeekPerformance(
                    dayOfWeek = day,
                    dayName = dayNames[day] ?: "Day $day",
                    sampleCount = group.size,
                    actualHourly = hourly,
                    confidence = computeConfidence(group.size, group.size.toDouble())
                )
            }
            .sortedByDescending { it.actualHourly }

        // Geographic zone clusters
        val zoneStats = observations
            .groupBy { it.zoneId }
            .map { (zone, group) ->
                val mins = group.sumOf { it.actualMinutes }.coerceAtLeast(1)
                val miles = group.sumOf { it.actualMileage ?: it.listedMileage }.coerceAtLeast(0.1)
                val pay = group.sumOf { it.finalPayout }
                val topMerchant = group.groupBy { it.merchantName }
                    .maxByOrNull { (_, g) ->
                        val m = g.sumOf { it.actualMinutes }.coerceAtLeast(1)
                        (g.sumOf { it.finalPayout } / m) * 60.0
                    }?.key ?: "—"
                ZoneClusterSummary(
                    zoneId = zone,
                    sampleCount = group.size,
                    actualHourly = (pay / mins) * 60.0,
                    averageDollarsPerMile = pay / miles,
                    topMerchant = topMerchant
                )
            }
            .sortedByDescending { it.actualHourly }

        // Overall & Delivery vs Shopping efficiency
        val totalEstMins = observations.sumOf { it.estimatedMinutes }.coerceAtLeast(1)
        val totalActMins = observations.sumOf { it.actualMinutes }.coerceAtLeast(1)
        val expectedHourly = (observations.sumOf { it.offeredPayout } / totalEstMins) * 60.0
        val actualHourly = (observations.sumOf { it.finalPayout } / totalActMins) * 60.0

        val deliveryObs = observations.filter { !it.isShopping }
        val shoppingObs = observations.filter { it.isShopping }
        val deliveryHourly = if (deliveryObs.isNotEmpty()) {
            (deliveryObs.sumOf { it.finalPayout } / deliveryObs.sumOf { it.actualMinutes }.coerceAtLeast(1)) * 60.0
        } else 0.0
        val shoppingHourly = if (shoppingObs.isNotEmpty()) {
            (shoppingObs.sumOf { it.finalPayout } / shoppingObs.sumOf { it.actualMinutes }.coerceAtLeast(1)) * 60.0
        } else 0.0
        val shoppingItemsTotal = shoppingObs.sumOf { it.shoppingItems }
        val shoppingSecPerItem = if (shoppingItemsTotal > 0) {
            (shoppingObs.sumOf { it.actualMinutes } * 60.0) / shoppingItemsTotal
        } else null

        val actualMileageObs = observations.filter { it.actualMileage != null && it.listedMileage > 0.0 }
        val avgReturnRatio = if (actualMileageObs.size >= 3) {
            actualMileageObs.map { (it.actualMileage!! - it.listedMileage) / it.listedMileage }.average()
        } else null

        // Only produce evidence-backed recommendations when predictiveEnabled && sufficient data
        val recommendations = mutableListOf<DaiRecommendation>()
        if (predictiveEnabled && total >= MIN_TOTAL_OBSERVATIONS_FOR_ADAPTIVE_MODE) {
            merchantStats.firstOrNull { it.sampleCount >= 2 }?.let { top ->
                recommendations += DaiRecommendation(
                    title = "Top Profitable Merchant: ${top.merchantName}",
                    detail = String.format(
                        Locale.US,
                        "Averaging $%.2f/hr actual (wait %.1f min) vs $%.2f/hr expected.",
                        top.actualHourly,
                        top.averageWaitMinutes,
                        top.expectedHourly
                    ),
                    sampleCount = top.sampleCount,
                    confidencePercent = (top.confidence * 100).toInt()
                )
            }
            merchantStats.firstOrNull { it.sampleCount >= 2 && it.averageWaitMinutes >= 10.0 }?.let { slow ->
                recommendations += DaiRecommendation(
                    title = "High Wait Alert: ${slow.merchantName}",
                    detail = String.format(
                        Locale.US,
                        "Average wait %.1f min reduces real hourly rate to $%.2f/hr.",
                        slow.averageWaitMinutes,
                        slow.actualHourly
                    ),
                    sampleCount = slow.sampleCount,
                    confidencePercent = (slow.confidence * 100).toInt()
                )
            }
            windowStats.firstOrNull { it.sampleCount >= 2 }?.let { bestWin ->
                recommendations += DaiRecommendation(
                    title = "Strongest Window: ${bestWin.label}",
                    detail = String.format(
                        Locale.US,
                        "Observed $%.2f/hr actual across %d verified deliveries.",
                        bestWin.actualHourly,
                        bestWin.sampleCount
                    ),
                    sampleCount = bestWin.sampleCount,
                    confidencePercent = (bestWin.confidence * 100).toInt()
                )
            }
        }

        return DaiInsightsSnapshot(
            totalVerifiedObservations = total,
            adaptiveRatingEligible = eligible,
            minObservationsForAdaptive = MIN_TOTAL_OBSERVATIONS_FOR_ADAPTIVE_MODE,
            merchantRankings = merchantStats,
            bestTimeWindows = windowStats,
            bestDaysOfWeek = dayStats,
            zoneClusters = zoneStats,
            expectedOverallHourly = expectedHourly,
            actualOverallHourly = actualHourly,
            deliveryEfficiencyHourly = deliveryHourly,
            shoppingEfficiencyHourly = shoppingHourly,
            shoppingSecondsPerItem = shoppingSecPerItem,
            averageReturnTravelRatio = avgReturnRatio,
            recommendations = recommendations,
            hasSufficientDataForForecast = total >= MIN_TOTAL_OBSERVATIONS_FOR_ADAPTIVE_MODE
        )
    }

    private fun computeConfidence(sampleCount: Int, recencyWeightSum: Double): Double {
        val sampleFactor = (sampleCount / 10.0).coerceIn(0.0, 1.0)
        val recencyFactor = (recencyWeightSum / 6.0).coerceIn(0.0, 1.0)
        return ((sampleFactor * 0.6) + (recencyFactor * 0.4)).coerceIn(0.1, 1.0)
    }
}
