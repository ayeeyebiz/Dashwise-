package com.example.dashwise.rating

import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.model.RatingCategory
import kotlin.math.roundToInt

data class SmartRatingInput(
    val offeredPayout: Double,
    val listedMileage: Double,
    val estimatedMinutes: Int,
    val pickupCount: Int = 1,
    val dropoffCount: Int = 1,
    val isShopping: Boolean = false,
    val shoppingItemCount: Int = 0,
    val shoppingUnitCount: Int = 0,
    val isAddOn: Boolean = false,
    val daiAdjustedMinutesDelta: Double = 0.0
)

data class SmartRatingResult(
    val score: Int,
    val category: RatingCategory,
    val dollarsPerMile: Double,
    val estimatedHourly: Double,
    val effectiveMileage: Double,
    val effectiveMinutes: Double,
    val estimatedExpense: Double,
    val estimatedProfit: Double,
    val hourlySubScore: Int,
    val dollarsPerMileSubScore: Int,
    val distanceSubScore: Int,
    val payoutSubScore: Int,
    val complexitySubScore: Int,
    val appliedDaiDeltaMinutes: Double
)

/**
 * Deterministic, transparent Smart Rating engine (0-100).
 * Default goals: $2.00/mi, $25.00/hr, <= 5.0 miles ideal distance.
 * Weights: Hourly 35%, $/mi 30%, Distance efficiency 15%, Payout quality 10%, Complexity 10%.
 */
class SmartRatingEngine {

    companion object {
        const val DEFAULT_TARGET_DPM = 2.00
        const val DEFAULT_TARGET_HOURLY = 25.00
        const val DEFAULT_IDEAL_DISTANCE = 5.0
        const val DEFAULT_EXPENSE_PER_MILE = 0.35

        private const val WEIGHT_HOURLY = 0.35
        private const val WEIGHT_DPM = 0.30
        private const val WEIGHT_DISTANCE = 0.15
        private const val WEIGHT_PAYOUT = 0.10
        private const val WEIGHT_COMPLEXITY = 0.10
    }

    fun evaluate(
        input: SmartRatingInput,
        profile: RuleProfileEntity? = null,
        applyAdaptiveDelta: Boolean = false
    ): SmartRatingResult {
        val useCustom = profile?.useCustomRules == true
        val targetDpm = when {
            !useCustom -> DEFAULT_TARGET_DPM
            input.isShopping -> profile!!.shoppingTargetDollarsPerMile
            else -> profile!!.deliveryTargetDollarsPerMile
        }.coerceAtLeast(0.50)

        val targetHourly = when {
            !useCustom -> DEFAULT_TARGET_HOURLY
            input.isShopping -> profile!!.shoppingTargetHourly
            else -> profile!!.deliveryTargetHourly
        }.coerceAtLeast(10.0)

        val idealDistance = when {
            !useCustom -> DEFAULT_IDEAL_DISTANCE
            input.isShopping -> profile!!.shoppingIdealMileage
            else -> profile!!.deliveryIdealDistance
        }.coerceAtLeast(1.0)

        val expensePerMile = (profile?.vehicleExpensePerMile ?: DEFAULT_EXPENSE_PER_MILE).coerceAtLeast(0.0)
        val returnAdjPct = if (useCustom && !input.isAddOn) {
            (profile?.returnTravelAdjustmentPercent ?: 0.0).coerceIn(0.0, 100.0)
        } else {
            0.0
        }

        val safeMiles = input.listedMileage.coerceAtLeast(0.1)
        val effectiveMileage = safeMiles * (1.0 + returnAdjPct / 100.0)

        val appliedDelta = if (applyAdaptiveDelta) input.daiAdjustedMinutesDelta else 0.0
        val shoppingFloorMinutes = if (input.isShopping && input.shoppingItemCount > 0) {
            val extraUnits = (input.shoppingUnitCount - input.shoppingItemCount).coerceAtLeast(0)
            (input.shoppingItemCount * 1.15) + (extraUnits * 0.30) + (safeMiles * 2.2) + 4.0
        } else {
            0.0
        }
        val baseMinutes = maxOf(input.estimatedMinutes.toDouble(), shoppingFloorMinutes)
        val effectiveMinutes = (baseMinutes + appliedDelta).coerceAtLeast(3.0)

        val dollarsPerMile = input.offeredPayout / effectiveMileage
        val estimatedHourly = (input.offeredPayout / effectiveMinutes) * 60.0
        val estimatedExpense = effectiveMileage * expensePerMile
        val estimatedProfit = input.offeredPayout - estimatedExpense

        // Normalize each factor strictly to 0..100
        val hourlySub = normalizeRatio(estimatedHourly / targetHourly)
        val dpmSub = normalizeRatio(dollarsPerMile / targetDpm)

        // Ideal distance is NOT a hard max: longer trips smoothly taper, allowing great pay/hourly to score well
        val distanceSub = if (effectiveMileage <= idealDistance) {
            100
        } else {
            val excessRatio = (effectiveMileage - idealDistance) / idealDistance.coerceAtLeast(2.0)
            (100.0 - excessRatio * 35.0).roundToInt().coerceIn(25, 100)
        }

        val payoutAnchor = when {
            input.isAddOn -> 5.50
            input.isShopping -> 14.0
            else -> 10.0
        }
        val payoutSub = normalizeRatio(input.offeredPayout / payoutAnchor)

        // Delivery & shopping complexity sub-score
        var complexity = 100.0
        var shoppingItemWorkloadPenalty = 0.0
        if (!input.isAddOn) {
            if (input.pickupCount > 1) complexity -= (input.pickupCount - 1) * 14.0
            if (input.dropoffCount > 1) complexity -= (input.dropoffCount - 1) * 12.0
        } else {
            // Incremental add-on has smaller marginal overhead
            complexity -= 6.0
        }
        if (input.isShopping) {
            val idealItems = if (useCustom) profile!!.shoppingIdealItemCount else 10
            if (input.shoppingItemCount > idealItems) {
                val excessItems = input.shoppingItemCount - idealItems
                complexity -= excessItems * 3.0
                shoppingItemWorkloadPenalty = (excessItems * 0.9).coerceAtMost(20.0)
            } else if (input.shoppingItemCount > 0) {
                complexity -= input.shoppingItemCount * 1.2
            }
            val extraUnits = (input.shoppingUnitCount - input.shoppingItemCount).coerceAtLeast(0)
            if (extraUnits > 6) {
                complexity -= (extraUnits - 6) * 0.8
                shoppingItemWorkloadPenalty += ((extraUnits - 6) * 0.25).coerceAtMost(6.0)
            }
        }
        val complexitySub = complexity.roundToInt().coerceIn(10, 100)

        val weighted = (hourlySub * WEIGHT_HOURLY) +
            (dpmSub * WEIGHT_DPM) +
            (distanceSub * WEIGHT_DISTANCE) +
            (payoutSub * WEIGHT_PAYOUT) +
            (complexitySub * WEIGHT_COMPLEXITY) -
            shoppingItemWorkloadPenalty

        // Profitability safeguard: if net profit is negative, cap score
        val rawScore = if (estimatedProfit <= 0.0) {
            weighted.roundToInt().coerceAtMost(25)
        } else {
            weighted.roundToInt()
        }
        val clampedScore = rawScore.coerceIn(0, 100)

        return SmartRatingResult(
            score = clampedScore,
            category = RatingCategory.fromScore(clampedScore),
            dollarsPerMile = dollarsPerMile,
            estimatedHourly = estimatedHourly,
            effectiveMileage = effectiveMileage,
            effectiveMinutes = effectiveMinutes,
            estimatedExpense = estimatedExpense,
            estimatedProfit = estimatedProfit,
            hourlySubScore = hourlySub,
            dollarsPerMileSubScore = dpmSub,
            distanceSubScore = distanceSub,
            payoutSubScore = payoutSub,
            complexitySubScore = complexitySub,
            appliedDaiDeltaMinutes = appliedDelta
        )
    }

    private fun normalizeRatio(ratio: Double): Int {
        // 1.0x target => 85 score, 1.3x+ target => 100, 0.5x target => 42
        val score = when {
            ratio >= 1.30 -> 100.0
            ratio >= 1.00 -> 85.0 + ((ratio - 1.00) / 0.30) * 15.0
            ratio >= 0.0 -> (ratio / 1.00) * 85.0
            else -> 0.0
        }
        return score.roundToInt().coerceIn(0, 100)
    }
}
