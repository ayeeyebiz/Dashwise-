package com.example.dashwise.rating

import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.model.RatingCategory
import java.util.Locale
import kotlin.math.max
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
    val isHeavyItem: Boolean = false,
    val platformDurationIncludesShopping: Boolean = true,
    val shoppingTaskMinutes: Double? = null,
    val daiAdjustedMinutesDelta: Double = 0.0
)

data class RatingComponentBreakdown(
    val label: String,
    val earnedPoints: Double,
    val maxPoints: Int,
    val ratio: Double
)

data class AppliedCeiling(
    val label: String,
    val maxAllowedScore: Int,
    val reason: String
)

data class SmartRatingResult(
    val score: Int,
    val category: RatingCategory,
    // Effective economics (primary)
    val dollarsPerMile: Double,
    val estimatedHourly: Double,
    val listedDollarsPerMile: Double = dollarsPerMile,
    val effectiveMileageTarget: Double = 2.0 / 1.7,
    val returnMileage: Double = 0.0,
    val returnMinutes: Double = 0.0,
    val effectiveMileage: Double,
    val effectiveMinutes: Double,
    val preReturnMinutes: Double = effectiveMinutes,
    val estimatedShoppingMinutes: Double = 0.0,
    // Fuel & after-fuel profitability (Step 3)
    val estimatedGallonsUsed: Double = 0.0,
    val estimatedExpense: Double,
    val estimatedProfit: Double,
    val effectiveHourlyAfterFuel: Double = estimatedHourly,
    // Ratios & penalties
    val distanceFactor: Double = 1.0,
    val hourlyRatio: Double = 0.0,
    val rawMileageAttainmentRatio: Double = 0.0,
    val mileageRatio: Double = 0.0,
    val payoutRatio: Double = 0.0,
    val fuelEfficiencyRatio: Double = 0.0,
    val heavyItemPenaltyApplied: Int = 0,
    val weightedScoreBeforeCeilings: Int = score,
    // Ceilings & pass/fail explainability
    val appliedCeilings: List<AppliedCeiling> = emptyList(),
    val componentBreakdown: List<RatingComponentBreakdown> = emptyList(),
    val passesSmartRules: Boolean = false,
    val meetsIdealTargets: Boolean = false,
    val exceededMaxShoppingDuration: Boolean = false,
    val isRatingWithheld: Boolean = false,
    val withheldReason: String? = null,
    val explanationReasons: List<String> = emptyList(),
    // Legacy normalized 0..100 sub-scores kept for backward UI/test compatibility
    val hourlySubScore: Int = 0,
    val dollarsPerMileSubScore: Int = 0,
    val distanceSubScore: Int = 100,
    val payoutSubScore: Int = 0,
    val complexitySubScore: Int = 100,
    val appliedDaiDeltaMinutes: Double = 0.0
)

/**
 * Deterministic, local, real-world profitability Smart Rating Engine for DashWise.
 *
 * Implements Steps 1–19:
 * - Real-world return mileage & time (default 70% return at 25 mph)
 * - Auto-adjusting effective $/mile target (listedTarget / (1 + returnPct / 100))
 * - Fuel cost & after-fuel hourly profitability (gas price affects expenses, NOT Smart Rating)
 * - 5-mile ideal distance penalty factor (10% per mile above ideal)
 * - Strictly clamped weighted components summing to 100 (Delivery: 35/40/20/5, Shopping: 35/25/20/10/5/5)
 * - Shopping time model (5 + 2*unique + 0.5*(units - unique)) without double-counting
 * - Quick Shopping Protection ceilings, 45-min shopping duration ceiling, heavy-item 10-pt penalty
 * - Mileage attainment, hourly attainment, and standalone delivery payout ceilings
 * - Proportional Custom Rating Balance weight redistribution summing to exactly 100
 */
class SmartRatingEngine {

    companion object {
        // Step 1 — Factory defaults
        const val DEFAULT_TARGET_HOURLY = 20.00
        const val DEFAULT_TARGET_LISTED_DPM = 2.00
        const val DEFAULT_TARGET_DPM = DEFAULT_TARGET_LISTED_DPM
        const val DEFAULT_IDEAL_DISTANCE = 5.0
        const val DEFAULT_RETURN_PERCENT = 70.0
        const val DEFAULT_RETURN_SPEED_MPH = 25.0
        const val DEFAULT_VEHICLE_MPG = 22.0
        const val REFERENCE_MPG = 22.0
        const val DEFAULT_GAS_PRICE = 3.41
        const val DEFAULT_FARE_BENCHMARK = 7.00
        const val DEFAULT_MIN_PASSING_SCORE = 70
        const val DEFAULT_AUTO_ACCEPT_SCORE = 80
        const val DEFAULT_AUTO_DECLINE_BELOW_SCORE = 70
        const val DEFAULT_SHOPPING_MIN_PER_UNIQUE_ITEM = 2.0
        const val DEFAULT_SHOPPING_MIN_PER_EXTRA_UNIT = 0.5
        const val DEFAULT_SHOPPING_CHECKOUT_MINUTES = 5.0
        const val DEFAULT_MAX_SHOPPING_DURATION_BEFORE_RETURN = 45
        const val DEFAULT_HEAVY_ITEM_PENALTY = 10

        // Step 6 — Default Delivery weights (sum = 100)
        const val DEFAULT_DELIVERY_WEIGHT_HOURLY = 35
        const val DEFAULT_DELIVERY_WEIGHT_MILEAGE = 40
        const val DEFAULT_DELIVERY_WEIGHT_PAYOUT = 20
        const val DEFAULT_DELIVERY_WEIGHT_FUEL = 5

        // Step 8 — Default Shopping weights (sum = 100)
        const val DEFAULT_SHOPPING_WEIGHT_ITEMS = 35
        const val DEFAULT_SHOPPING_WEIGHT_HOURLY = 25
        const val DEFAULT_SHOPPING_WEIGHT_MILEAGE = 20
        const val DEFAULT_SHOPPING_WEIGHT_PAYOUT = 10
        const val DEFAULT_SHOPPING_WEIGHT_EFFICIENCY = 5
        const val DEFAULT_SHOPPING_WEIGHT_FUEL = 5

        // Step 13 — Minimum passing earnings tolerances
        const val MIN_PASSING_HOURLY_RATIO = 0.85
        const val MIN_PASSING_MILEAGE_RATIO = 0.90

        /**
         * Step 19: Proportionally redistributes remaining points across all other components
         * whenever one weight slider is adjusted so the weights ALWAYS total exactly 100.
         */
        fun rebalanceWeights(
            weights: List<Int>,
            changedIndex: Int,
            newValue: Int
        ): List<Int> {
            if (weights.isEmpty() || changedIndex !in weights.indices) return weights
            val clampedNew = newValue.coerceIn(0, 100)
            val remaining = 100 - clampedNew
            val otherIndices = weights.indices.filter { it != changedIndex }
            if (otherIndices.isEmpty()) return listOf(100)

            val result = weights.toMutableList()
            result[changedIndex] = clampedNew

            val otherSum = otherIndices.sumOf { weights[it].coerceAtLeast(0) }
            if (otherSum <= 0) {
                val base = remaining / otherIndices.size
                var rem = remaining % otherIndices.size
                for (idx in otherIndices) {
                    result[idx] = base + if (rem > 0) { rem--; 1 } else 0
                }
                return result
            }

            // Largest-remainder proportional redistribution guarantees exact sum == 100
            val exactShares = otherIndices.map { idx ->
                idx to (weights[idx].coerceAtLeast(0).toDouble() / otherSum.toDouble()) * remaining
            }
            var assigned = 0
            val floors = exactShares.map { (idx, share) ->
                val f = kotlin.math.floor(share).toInt()
                assigned += f
                Triple(idx, f, share - f)
            }.toMutableList()

            var leftover = remaining - assigned
            val byRemainder = floors.sortedByDescending { it.third }
            for ((idx, f, _) in floors) {
                result[idx] = f
            }
            var i = 0
            while (leftover > 0 && i < byRemainder.size) {
                result[byRemainder[i].first] = result[byRemainder[i].first] + 1
                leftover--
                i++
            }
            return result
        }

        fun calculateShoppingMinutes(
            uniqueItems: Int,
            totalUnits: Int,
            checkoutMinutes: Double = DEFAULT_SHOPPING_CHECKOUT_MINUTES,
            minutesPerUniqueItem: Double = DEFAULT_SHOPPING_MIN_PER_UNIQUE_ITEM,
            minutesPerAdditionalUnit: Double = DEFAULT_SHOPPING_MIN_PER_EXTRA_UNIT
        ): Double {
            if (uniqueItems <= 0) return 0.0
            val effectiveUnits = if (totalUnits >= uniqueItems) totalUnits else uniqueItems
            val extraUnits = (effectiveUnits - uniqueItems).coerceAtLeast(0)
            return checkoutMinutes +
                (uniqueItems * minutesPerUniqueItem) +
                (extraUnits * minutesPerAdditionalUnit)
        }
    }

    fun evaluate(
        input: SmartRatingInput,
        profile: RuleProfileEntity? = null,
        applyAdaptiveDelta: Boolean = false
    ): SmartRatingResult {
        // Validate required inputs — never fabricate missing payout, mileage, time, or shopping item count
        if (input.offeredPayout <= 0.0 || !input.offeredPayout.isFinite()) {
            return withheldResult("Order payout is missing or invalid")
        }
        if (input.listedMileage <= 0.0 || !input.listedMileage.isFinite()) {
            return withheldResult("Listed mileage is missing or invalid")
        }
        if (input.estimatedMinutes <= 0) {
            return withheldResult("Estimated duration is missing or invalid")
        }
        if (input.isShopping && input.shoppingItemCount <= 0) {
            return withheldResult("Shopping item count unavailable — rating withheld")
        }

        // Resolve profile configuration with exact factory defaults (Step 1)
        val targetHourly = (profile?.deliveryTargetHourly ?: DEFAULT_TARGET_HOURLY).coerceAtLeast(1.0)
        val listedMileageTarget = (profile?.deliveryTargetDollarsPerMile ?: DEFAULT_TARGET_LISTED_DPM).coerceAtLeast(0.10)
        val idealDistance = (profile?.deliveryIdealDistance ?: DEFAULT_IDEAL_DISTANCE).coerceAtLeast(0.5)
        val returnPercent = (profile?.returnTravelAdjustmentPercent ?: DEFAULT_RETURN_PERCENT).coerceIn(0.0, 200.0)
        val returnSpeedMph = (profile?.returnTravelSpeedMph ?: DEFAULT_RETURN_SPEED_MPH).coerceAtLeast(5.0)
        val vehicleMpg = (profile?.vehicleMpg ?: DEFAULT_VEHICLE_MPG).coerceAtLeast(1.0)
        val gasPrice = (profile?.gasPricePerGallon ?: DEFAULT_GAS_PRICE).coerceAtLeast(0.0)
        val fareBenchmark = (profile?.fareBenchmark ?: DEFAULT_FARE_BENCHMARK).coerceAtLeast(1.0)
        val minPassingScore = (profile?.deliveryMinSmartRating ?: DEFAULT_MIN_PASSING_SCORE).coerceIn(0, 100)
        val quickShopProtection = profile?.quickShoppingProtectionEnabled ?: true
        val heavyPenalty = (profile?.heavyItemPenaltyPoints ?: DEFAULT_HEAVY_ITEM_PENALTY).coerceAtLeast(0)
        val maxShopDurationBeforeReturn = (profile?.shoppingMaxDuration ?: DEFAULT_MAX_SHOPPING_DURATION_BEFORE_RETURN).coerceAtLeast(5)
        val checkoutMin = (profile?.shoppingCheckoutMinutes ?: DEFAULT_SHOPPING_CHECKOUT_MINUTES).coerceAtLeast(0.0)
        val minPerUnique = (profile?.shoppingMinutesPerUniqueItem ?: DEFAULT_SHOPPING_MIN_PER_UNIQUE_ITEM).coerceAtLeast(0.0)
        val minPerExtraUnit = (profile?.shoppingMinutesPerAdditionalUnit ?: DEFAULT_SHOPPING_MIN_PER_EXTRA_UNIT).coerceAtLeast(0.0)
        val useCustomWeights = profile?.customRatingBalanceEnabled == true

        // Step 2 — Real-world return mileage & time (applied once to the route)
        val listedMiles = input.listedMileage
        val returnMileage = listedMiles * (returnPercent / 100.0)
        val effectiveMileage = listedMiles + returnMileage
        val returnMinutes = (returnMileage / returnSpeedMph) * 60.0
        val effectiveMileageTarget = listedMileageTarget / (1.0 + returnPercent / 100.0)

        // Step 7 — Shopping time model (without double-counting platform shopping duration)
        val estimatedShoppingMinutes = if (input.isShopping) {
            calculateShoppingMinutes(
                uniqueItems = input.shoppingItemCount,
                totalUnits = input.shoppingUnitCount,
                checkoutMinutes = checkoutMin,
                minutesPerUniqueItem = minPerUnique,
                minutesPerAdditionalUnit = minPerExtraUnit
            )
        } else {
            0.0
        }

        val appliedDelta = if (applyAdaptiveDelta) input.daiAdjustedMinutesDelta else 0.0
        val preReturnMinutes = if (input.isShopping && !input.platformDurationIncludesShopping) {
            (input.estimatedMinutes.toDouble() + estimatedShoppingMinutes + appliedDelta).coerceAtLeast(1.0)
        } else {
            (input.estimatedMinutes.toDouble() + appliedDelta).coerceAtLeast(1.0)
        }
        val effectiveMinutes = (preReturnMinutes + returnMinutes).coerceAtLeast(1.0)

        // Step 2 — Core earnings metrics (full Double precision internally)
        val listedDpm = input.offeredPayout / listedMiles
        val effectiveDpm = input.offeredPayout / effectiveMileage
        val effectiveGrossHourly = (input.offeredPayout * 60.0) / effectiveMinutes

        // Step 3 — Fuel costs & after-fuel profitability (gas price NEVER changes Smart Rating score!)
        val gallonsUsed = effectiveMileage / vehicleMpg
        val estimatedFuelCost = gallonsUsed * gasPrice
        val earningsAfterFuel = input.offeredPayout - estimatedFuelCost
        val effectiveHourlyAfterFuel = (earningsAfterFuel * 60.0) / effectiveMinutes

        // Step 4 — Ideal distance penalty
        val distanceFactor = (1.0 - max(0.0, listedMiles - idealDistance) * 0.10).coerceIn(0.0, 1.0)

        // Step 5 — Component ratios
        val hourlyRatio = effectiveGrossHourly / targetHourly
        val rawMileageAttainmentRatio = effectiveDpm / effectiveMileageTarget
        val mileageRatio = rawMileageAttainmentRatio * distanceFactor
        val payoutRatio = input.offeredPayout / fareBenchmark
        val fuelEfficiencyRatio = mileageRatio * (vehicleMpg / REFERENCE_MPG)

        // Steps 6, 8, 19 — Weighted components (clamped 0..1 per component, weights sum to 100)
        val components = mutableListOf<RatingComponentBreakdown>()
        val weightedAfterPenalties: Int
        val heavyPenaltyApplied: Int

        if (!input.isShopping) {
            val (wHourly, wMileage, wPayout, wFuel) = resolveDeliveryWeights(profile, useCustomWeights)
            val hourlyPts = wHourly * clamp01(hourlyRatio)
            val mileagePts = wMileage * clamp01(mileageRatio)
            val payoutPts = wPayout * clamp01(payoutRatio)
            val fuelPts = wFuel * clamp01(fuelEfficiencyRatio)

            components += RatingComponentBreakdown("Effective Hourly", hourlyPts, wHourly, clamp01(hourlyRatio))
            components += RatingComponentBreakdown("Mileage Efficiency", mileagePts, wMileage, clamp01(mileageRatio))
            components += RatingComponentBreakdown("Order Payout", payoutPts, wPayout, clamp01(payoutRatio))
            components += RatingComponentBreakdown("Fuel Efficiency", fuelPts, wFuel, clamp01(fuelEfficiencyRatio))

            weightedAfterPenalties = (hourlyPts + mileagePts + payoutPts + fuelPts).roundToInt().coerceIn(0, 100)
            heavyPenaltyApplied = 0
        } else {
            val (wItems, wHourly, wMileage, wPayout, wEff, wFuel) = resolveShoppingWeights(profile, useCustomWeights)
            val itemRatio = (1.0 - (input.shoppingItemCount - 5) * 0.05).coerceIn(0.10, 1.00)
            val shopEffRatio = if (estimatedShoppingMinutes > 0.0) 20.0 / estimatedShoppingMinutes else 0.0

            val itemsPts = wItems * itemRatio
            val hourlyPts = wHourly * clamp01(hourlyRatio)
            val mileagePts = wMileage * clamp01(mileageRatio)
            val payoutPts = wPayout * clamp01(payoutRatio)
            val shopEffPts = wEff * clamp01(shopEffRatio)
            val fuelPts = wFuel * clamp01(fuelEfficiencyRatio)

            components += RatingComponentBreakdown("Unique Items", itemsPts, wItems, itemRatio)
            components += RatingComponentBreakdown("Effective Hourly", hourlyPts, wHourly, clamp01(hourlyRatio))
            components += RatingComponentBreakdown("Mileage Efficiency", mileagePts, wMileage, clamp01(mileageRatio))
            components += RatingComponentBreakdown("Order Payout", payoutPts, wPayout, clamp01(payoutRatio))
            components += RatingComponentBreakdown("Shopping Efficiency", shopEffPts, wEff, clamp01(shopEffRatio))
            components += RatingComponentBreakdown("Fuel Efficiency", fuelPts, wFuel, clamp01(fuelEfficiencyRatio))

            val rawRounded = (hourlyPts + mileagePts + itemsPts + payoutPts + shopEffPts + fuelPts).roundToInt()
            heavyPenaltyApplied = if (input.isHeavyItem) heavyPenalty else 0
            weightedAfterPenalties = (rawRounded - heavyPenaltyApplied).coerceIn(0, 100)
        }

        // Steps 9, 10, 11, 12 — Score Ceilings (a ceiling can ONLY lower a rating!)
        val ceilings = mutableListOf<AppliedCeiling>()

        // Step 11 — Hourly profitability ceiling
        val hourlyCeiling = hourlyCeilingForRatio(hourlyRatio)
        if (hourlyCeiling < 100) {
            ceilings += AppliedCeiling(
                label = "Hourly Ceiling",
                maxAllowedScore = hourlyCeiling,
                reason = String.format(
                    Locale.US,
                    "Effective hourly $%.2f/hr is %.0f%% of $%.2f/hr target (max %d)",
                    effectiveGrossHourly,
                    hourlyRatio * 100.0,
                    targetHourly,
                    hourlyCeiling
                )
            )
        }

        // Step 10 — Mileage profitability ceiling (uses raw effective $/mi ratio BEFORE distance penalty!)
        val mileageCeiling = mileageCeilingForRatio(rawMileageAttainmentRatio)
        if (mileageCeiling < 100) {
            ceilings += AppliedCeiling(
                label = "Mileage Ceiling",
                maxAllowedScore = mileageCeiling,
                reason = String.format(
                    Locale.US,
                    "Effective $%.2f/mi is %.0f%% of $%.2f/eff mi target (max %d)",
                    effectiveDpm,
                    rawMileageAttainmentRatio * 100.0,
                    effectiveMileageTarget,
                    mileageCeiling
                )
            )
        }

        // Step 9 — Quick Shopping Protection item-count ceiling & 45-min duration ceiling
        var shoppingItemCeiling = 100
        var shoppingDurationCeiling = 100
        var exceededMaxShopDuration = false
        if (input.isShopping) {
            if (quickShopProtection) {
                shoppingItemCeiling = quickShoppingItemCeiling(input.shoppingItemCount)
                if (shoppingItemCeiling < 100) {
                    ceilings += AppliedCeiling(
                        label = "Quick Shopping Ceiling",
                        maxAllowedScore = shoppingItemCeiling,
                        reason = "${input.shoppingItemCount} unique items capped at $shoppingItemCeiling"
                    )
                }
            }
            val durationCheckMinutes = input.shoppingTaskMinutes ?: preReturnMinutes
            if (durationCheckMinutes > maxShopDurationBeforeReturn.toDouble()) {
                exceededMaxShopDuration = true
                shoppingDurationCeiling = 69
                ceilings += AppliedCeiling(
                    label = "Shopping Duration Ceiling",
                    maxAllowedScore = 69,
                    reason = String.format(
                        Locale.US,
                        "Shopping duration %.0fm exceeds %dm pre-return limit (max 69)",
                        durationCheckMinutes,
                        maxShopDurationBeforeReturn
                    )
                )
            }
        }

        // Step 12 — Standalone delivery payout protection (NOT applied to add-ons or shopping orders)
        var deliveryPayoutCeiling = 100
        if (!input.isShopping && !input.isAddOn) {
            deliveryPayoutCeiling = deliveryPayoutCeilingForPayout(input.offeredPayout)
            if (deliveryPayoutCeiling < 100) {
                ceilings += AppliedCeiling(
                    label = "Delivery Payout Ceiling",
                    maxAllowedScore = deliveryPayoutCeiling,
                    reason = String.format(
                        Locale.US,
                        "Standalone payout $%.2f capped at %d (benchmark $%.2f)",
                        input.offeredPayout,
                        deliveryPayoutCeiling,
                        fareBenchmark
                    )
                )
            }
        }

        // Step 13 — Final Smart Rating = lowest applicable value
        val finalScore = minOf(
            weightedAfterPenalties,
            hourlyCeiling,
            mileageCeiling,
            shoppingItemCeiling,
            shoppingDurationCeiling,
            deliveryPayoutCeiling
        ).coerceIn(0, 100)

        // Only keep ceilings that actively constrained or capped the order in the breakdown list
        val effectiveAppliedCeilings = ceilings.filter { it.maxAllowedScore <= weightedAfterPenalties }

        // Step 13 — Passing offer conditions
        val meetsScore = finalScore >= minPassingScore
        val meetsHourlyMin = hourlyRatio >= MIN_PASSING_HOURLY_RATIO
        val meetsMileageMin = rawMileageAttainmentRatio >= MIN_PASSING_MILEAGE_RATIO
        val passesSmartRules = meetsScore && meetsHourlyMin && meetsMileageMin && !exceededMaxShopDuration
        val meetsIdealTargets = passesSmartRules && hourlyRatio >= 1.0 && rawMileageAttainmentRatio >= 1.0 && distanceFactor >= 1.0

        val reasons = mutableListOf<String>()
        if (passesSmartRules) {
            if (meetsIdealTargets) {
                reasons += "Meets full ideal hourly and mileage profitability targets"
            } else {
                reasons += "Passes minimum Smart Rules tolerances (below full ideal targets)"
            }
        } else {
            if (!meetsScore) {
                reasons += "Smart Rating $finalScore is below minimum passing score ($minPassingScore)"
            }
            if (!meetsHourlyMin) {
                reasons += String.format(
                    Locale.US,
                    "Effective hourly $%.2f/hr is below 85%% minimum ($%.2f/hr)",
                    effectiveGrossHourly,
                    targetHourly * MIN_PASSING_HOURLY_RATIO
                )
            }
            if (!meetsMileageMin) {
                reasons += String.format(
                    Locale.US,
                    "Effective $%.2f/mi is below 90%% minimum ($%.2f/eff mi)",
                    effectiveDpm,
                    effectiveMileageTarget * MIN_PASSING_MILEAGE_RATIO
                )
            }
            if (exceededMaxShopDuration) {
                reasons += "Exceeds ${maxShopDurationBeforeReturn}m pre-return shopping duration limit"
            }
        }
        if (heavyPenaltyApplied > 0) {
            reasons += "Heavy-item penalty applied (-$heavyPenaltyApplied pts)"
        }
        if (distanceFactor < 1.0) {
            reasons += String.format(
                Locale.US,
                "Distance %.1f mi exceeds %.1f mi ideal (%.0f%% distance factor)",
                listedMiles,
                idealDistance,
                distanceFactor * 100.0
            )
        }

        return SmartRatingResult(
            score = finalScore,
            category = RatingCategory.fromScore(finalScore),
            dollarsPerMile = effectiveDpm,
            estimatedHourly = effectiveGrossHourly,
            listedDollarsPerMile = listedDpm,
            effectiveMileageTarget = effectiveMileageTarget,
            returnMileage = returnMileage,
            returnMinutes = returnMinutes,
            effectiveMileage = effectiveMileage,
            effectiveMinutes = effectiveMinutes,
            preReturnMinutes = preReturnMinutes,
            estimatedShoppingMinutes = estimatedShoppingMinutes,
            estimatedGallonsUsed = gallonsUsed,
            estimatedExpense = estimatedFuelCost,
            estimatedProfit = earningsAfterFuel,
            effectiveHourlyAfterFuel = effectiveHourlyAfterFuel,
            distanceFactor = distanceFactor,
            hourlyRatio = hourlyRatio,
            rawMileageAttainmentRatio = rawMileageAttainmentRatio,
            mileageRatio = mileageRatio,
            payoutRatio = payoutRatio,
            fuelEfficiencyRatio = fuelEfficiencyRatio,
            heavyItemPenaltyApplied = heavyPenaltyApplied,
            weightedScoreBeforeCeilings = weightedAfterPenalties,
            appliedCeilings = effectiveAppliedCeilings,
            componentBreakdown = components,
            passesSmartRules = passesSmartRules,
            meetsIdealTargets = meetsIdealTargets,
            exceededMaxShoppingDuration = exceededMaxShopDuration,
            isRatingWithheld = false,
            withheldReason = null,
            explanationReasons = reasons,
            hourlySubScore = (clamp01(hourlyRatio) * 100.0).roundToInt(),
            dollarsPerMileSubScore = (clamp01(mileageRatio) * 100.0).roundToInt(),
            distanceSubScore = (distanceFactor * 100.0).roundToInt(),
            payoutSubScore = (clamp01(payoutRatio) * 100.0).roundToInt(),
            complexitySubScore = (clamp01(fuelEfficiencyRatio) * 100.0).roundToInt(),
            appliedDaiDeltaMinutes = appliedDelta
        )
    }

    private fun withheldResult(reason: String): SmartRatingResult = SmartRatingResult(
        score = 0,
        category = RatingCategory.REJECT,
        dollarsPerMile = 0.0,
        estimatedHourly = 0.0,
        listedDollarsPerMile = 0.0,
        effectiveMileage = 0.0,
        effectiveMinutes = 0.0,
        estimatedExpense = 0.0,
        estimatedProfit = 0.0,
        effectiveHourlyAfterFuel = 0.0,
        passesSmartRules = false,
        meetsIdealTargets = false,
        isRatingWithheld = true,
        withheldReason = reason,
        explanationReasons = listOf(reason)
    )

    private fun clamp01(value: Double): Double = value.coerceIn(0.0, 1.0)

    // Step 10 — Mileage profitability ceilings (before ideal-distance penalty)
    private fun mileageCeilingForRatio(attainmentRatio: Double): Int = when {
        attainmentRatio < 0.60 -> 39
        attainmentRatio < 0.75 -> 49
        attainmentRatio < 0.90 -> 59
        attainmentRatio < 0.95 -> 75
        attainmentRatio < 1.00 -> 85
        else -> 100
    }

    // Step 11 — Hourly profitability ceilings
    private fun hourlyCeilingForRatio(ratio: Double): Int = when {
        ratio < 0.50 -> 39
        ratio < 0.625 -> 49
        ratio < 0.75 -> 59
        ratio < 0.85 -> 69
        ratio < 0.90 -> 75
        ratio < 0.95 -> 85
        ratio < 1.00 -> 95
        else -> 100
    }

    // Step 9 — Quick Shopping Protection item ceilings
    private fun quickShoppingItemCeiling(uniqueItems: Int): Int = when {
        uniqueItems <= 5 -> 100
        uniqueItems <= 10 -> 95
        uniqueItems <= 15 -> 79
        uniqueItems <= 20 -> 69
        uniqueItems <= 25 -> 59
        else -> 49
    }

    // Step 12 — Standalone delivery payout protection ceiling
    private fun deliveryPayoutCeilingForPayout(payout: Double): Int = when {
        payout < 3.00 -> 39
        payout < 4.00 -> 59
        payout < 5.00 -> 69
        payout < 6.00 -> 79
        payout < 7.00 -> 89
        else -> 100
    }

    private data class DeliveryWeights(val hourly: Int, val mileage: Int, val payout: Int, val fuel: Int)
    private data class ShoppingWeights(
        val items: Int,
        val hourly: Int,
        val mileage: Int,
        val payout: Int,
        val efficiency: Int,
        val fuel: Int
    )

    private fun resolveDeliveryWeights(profile: RuleProfileEntity?, useCustom: Boolean): DeliveryWeights {
        if (!useCustom || profile == null) {
            return DeliveryWeights(
                DEFAULT_DELIVERY_WEIGHT_HOURLY,
                DEFAULT_DELIVERY_WEIGHT_MILEAGE,
                DEFAULT_DELIVERY_WEIGHT_PAYOUT,
                DEFAULT_DELIVERY_WEIGHT_FUEL
            )
        }
        val raw = listOf(
            profile.deliveryWeightHourly.coerceAtLeast(0),
            profile.deliveryWeightMileage.coerceAtLeast(0),
            profile.deliveryWeightPayout.coerceAtLeast(0),
            profile.deliveryWeightFuel.coerceAtLeast(0)
        )
        val normalized = if (raw.sum() == 100) raw else rebalanceWeights(raw, 0, raw[0])
        return DeliveryWeights(normalized[0], normalized[1], normalized[2], normalized[3])
    }

    private fun resolveShoppingWeights(profile: RuleProfileEntity?, useCustom: Boolean): ShoppingWeights {
        if (!useCustom || profile == null) {
            return ShoppingWeights(
                DEFAULT_SHOPPING_WEIGHT_ITEMS,
                DEFAULT_SHOPPING_WEIGHT_HOURLY,
                DEFAULT_SHOPPING_WEIGHT_MILEAGE,
                DEFAULT_SHOPPING_WEIGHT_PAYOUT,
                DEFAULT_SHOPPING_WEIGHT_EFFICIENCY,
                DEFAULT_SHOPPING_WEIGHT_FUEL
            )
        }
        val raw = listOf(
            profile.shoppingWeightItems.coerceAtLeast(0),
            profile.shoppingWeightHourly.coerceAtLeast(0),
            profile.shoppingWeightMileage.coerceAtLeast(0),
            profile.shoppingWeightPayout.coerceAtLeast(0),
            profile.shoppingWeightEfficiency.coerceAtLeast(0),
            profile.shoppingWeightFuel.coerceAtLeast(0)
        )
        val normalized = if (raw.sum() == 100) raw else rebalanceWeights(raw, 0, raw[0])
        return ShoppingWeights(normalized[0], normalized[1], normalized[2], normalized[3], normalized[4], normalized[5])
    }
}
