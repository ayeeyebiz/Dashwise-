package com.example.dashwise.addon

import com.example.dashwise.data.db.DeliveryStopEntity
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.parser.ParsedOffer
import com.example.dashwise.rating.SmartRatingEngine
import com.example.dashwise.rating.SmartRatingInput
import com.example.dashwise.rating.SmartRatingResult
import com.example.dashwise.stacked.StackedOrderManager
import java.util.Locale

data class AddOnEvaluation(
    val isSameStore: Boolean,
    val incrementalRating: SmartRatingResult,
    val combinedRating: SmartRatingResult,
    val projectedCombinedPayout: Double,
    val projectedCombinedMileage: Double,
    val projectedCombinedMinutes: Int,
    val projectedCombinedDropoffs: Int
)

data class AddOnAcceptResult(
    val updatedParentSession: OfferEntity,
    val linkedAddOnRecord: OfferEntity,
    val newChildStops: List<DeliveryStopEntity>,
    val allStops: List<DeliveryStopEntity> = newChildStops
)

/**
 * Handles incremental add-on offers while a delivery session is active (Step 18):
 * - Stores incremental values separately and evaluates incremental add-on (no standalone payout ceiling).
 * - Recalculates combined route profitability applying return mileage allowance ONCE to the combined route.
 * - Preserves BOTH original session and add-on as distinct records without double-counting payout/mileage.
 */
class AddonOrderManager(
    private val ratingEngine: SmartRatingEngine = SmartRatingEngine(),
    private val stackedManager: StackedOrderManager = StackedOrderManager()
) {
    fun evaluateIncrementalAddOn(
        activeParent: OfferEntity,
        parsedAddOn: ParsedOffer,
        profile: RuleProfileEntity?,
        applyAdaptiveDelta: Boolean = false,
        daiDeltaMinutes: Double = 0.0
    ): AddOnEvaluation {
        val addOnPay = parsedAddOn.offeredPayout ?: 0.0
        val addOnMiles = parsedAddOn.listedMileage ?: 0.1
        val isSameStore = activeParent.merchantName.equals(parsedAddOn.merchantName, ignoreCase = true)

        val incrementalRating = ratingEngine.evaluate(
            input = SmartRatingInput(
                offeredPayout = addOnPay,
                listedMileage = addOnMiles,
                estimatedMinutes = parsedAddOn.estimatedMinutes,
                pickupCount = if (isSameStore) 0 else 1,
                dropoffCount = parsedAddOn.dropoffCount,
                isShopping = parsedAddOn.isShopping,
                shoppingItemCount = parsedAddOn.shoppingItemCount,
                shoppingUnitCount = parsedAddOn.shoppingUnitCount,
                isAddOn = true,
                isHeavyItem = parsedAddOn.isHeavyItem,
                platformDurationIncludesShopping = parsedAddOn.hasExplicitDuration,
                daiAdjustedMinutesDelta = daiDeltaMinutes
            ),
            profile = profile,
            applyAdaptiveDelta = applyAdaptiveDelta
        )

        val combinedPayout = activeParent.offeredPayout + addOnPay
        val combinedMiles = activeParent.listedMileage + addOnMiles
        val combinedMinutes = activeParent.estimatedMinutes + parsedAddOn.estimatedMinutes
        val combinedDropoffs = activeParent.dropoffCount + parsedAddOn.dropoffCount
        val combinedPickups = if (isSameStore) activeParent.pickupCount else activeParent.pickupCount + parsedAddOn.pickupCount
        val combinedShopping = activeParent.isShopping || parsedAddOn.isShopping
        val combinedItems = activeParent.shoppingItemCount + parsedAddOn.shoppingItemCount
        val combinedUnits = activeParent.shoppingUnitCount + parsedAddOn.shoppingUnitCount

        // Apply return mileage allowance ONCE to the combined route (Step 18)
        val combinedRating = ratingEngine.evaluate(
            input = SmartRatingInput(
                offeredPayout = combinedPayout,
                listedMileage = combinedMiles,
                estimatedMinutes = combinedMinutes,
                pickupCount = combinedPickups,
                dropoffCount = combinedDropoffs,
                isShopping = combinedShopping,
                shoppingItemCount = combinedItems,
                shoppingUnitCount = combinedUnits,
                isAddOn = false,
                isHeavyItem = activeParent.isHeavyItem || parsedAddOn.isHeavyItem,
                platformDurationIncludesShopping = true
            ),
            profile = profile,
            applyAdaptiveDelta = false
        )

        return AddOnEvaluation(
            isSameStore = isSameStore,
            incrementalRating = incrementalRating,
            combinedRating = combinedRating,
            projectedCombinedPayout = combinedPayout,
            projectedCombinedMileage = combinedMiles,
            projectedCombinedMinutes = combinedMinutes,
            projectedCombinedDropoffs = combinedDropoffs
        )
    }

    fun acceptAddOn(
        activeParent: OfferEntity,
        existingStops: List<DeliveryStopEntity>,
        addOnOffer: OfferEntity,
        profile: RuleProfileEntity?,
        now: Long = System.currentTimeMillis()
    ): AddOnAcceptResult {
        val baseStops = if (existingStops.isEmpty()) {
            stackedManager.createInitialStopsForSession(
                parent = activeParent,
                stopMerchants = listOf(activeParent.merchantName),
                customerLabels = (1..activeParent.dropoffCount.coerceAtLeast(1)).map { "Customer $it" },
                isMixedShoppingAndRestaurant = activeParent.isMixedStack
            )
        } else {
            existingStops
        }

        // Idempotent guard: if this add-on offer was already merged into the active session, never duplicate stops or payout!
        if (baseStops.any { it.sourceOfferId == addOnOffer.id } || addOnOffer.parentSessionId == activeParent.id) {
            return AddOnAcceptResult(
                updatedParentSession = activeParent,
                linkedAddOnRecord = addOnOffer.copy(isAddOn = true, parentSessionId = activeParent.id, status = OfferStatus.ACCEPTED),
                newChildStops = emptyList(),
                allStops = baseStops
            )
        }

        val isSameStore = activeParent.merchantName.equals(addOnOffer.merchantName, ignoreCase = true)
        val combinedPayout = activeParent.offeredPayout + addOnOffer.offeredPayout
        val combinedMileage = activeParent.listedMileage + addOnOffer.listedMileage
        val combinedMinutes = activeParent.estimatedMinutes + addOnOffer.estimatedMinutes
        val combinedPickups = if (isSameStore) activeParent.pickupCount else activeParent.pickupCount + addOnOffer.pickupCount
        val addOnDropoffs = addOnOffer.dropoffCount.coerceAtLeast(1)
        val combinedDropoffs = maxOf(activeParent.dropoffCount, baseStops.size) + addOnDropoffs
        val combinedShoppingItems = activeParent.shoppingItemCount + addOnOffer.shoppingItemCount
        val combinedShoppingUnits = activeParent.shoppingUnitCount + addOnOffer.shoppingUnitCount
        val isMixed = activeParent.isMixedStack || (activeParent.isShopping != addOnOffer.isShopping)

        val validAddOnMerchant = !com.example.dashwise.parser.OfferParser.isUiChromeLabel(addOnOffer.merchantName) &&
            !com.example.dashwise.parser.OfferParser.isCustomerOrMenuItemLabel(addOnOffer.merchantName)
        val combinedMerchantLabel = if (isSameStore || !validAddOnMerchant || activeParent.merchantName.contains(addOnOffer.merchantName, ignoreCase = true)) {
            activeParent.merchantName
        } else {
            "${activeParent.merchantName} + ${addOnOffer.merchantName}"
        }

        val combinedRating = ratingEngine.evaluate(
            input = SmartRatingInput(
                offeredPayout = combinedPayout,
                listedMileage = combinedMileage,
                estimatedMinutes = combinedMinutes,
                pickupCount = combinedPickups,
                dropoffCount = combinedDropoffs,
                isShopping = activeParent.isShopping || addOnOffer.isShopping,
                shoppingItemCount = combinedShoppingItems,
                shoppingUnitCount = combinedShoppingUnits,
                isAddOn = false
            ),
            profile = profile
        )

        val updatedParent = activeParent.copy(
            merchantName = combinedMerchantLabel,
            offeredPayout = combinedPayout,
            listedMileage = combinedMileage,
            estimatedMinutes = combinedMinutes,
            pickupCount = combinedPickups,
            dropoffCount = combinedDropoffs,
            isStacked = true,
            isMixedStack = isMixed,
            isShopping = activeParent.isShopping || addOnOffer.isShopping,
            shoppingItemCount = combinedShoppingItems,
            shoppingUnitCount = combinedShoppingUnits,
            smartRating = combinedRating.score,
            ratingCategory = combinedRating.category,
            dollarsPerMile = combinedRating.dollarsPerMile,
            estimatedHourly = combinedRating.estimatedHourly,
            estimatedExpense = combinedRating.estimatedExpense,
            estimatedProfit = combinedRating.estimatedProfit
        )

        val linkedAddOn = addOnOffer.copy(
            isAddOn = true,
            parentSessionId = activeParent.id,
            status = OfferStatus.ACCEPTED,
            outcomeVerifiedAt = now
        )

        val rawNewStops = stackedManager.appendStopsForAddOn(
            parentId = activeParent.id,
            existingStops = baseStops,
            addOnOffer = linkedAddOn
        )
        val allBaseTerminal = baseStops.all { it.status.isTerminal() }
        val newStops = if (allBaseTerminal && rawNewStops.isNotEmpty()) {
            rawNewStops.mapIndexed { idx, stop ->
                if (idx == 0) stop.copy(status = com.example.dashwise.model.StopStatus.IN_PROGRESS) else stop
            }
        } else {
            rawNewStops
        }

        return AddOnAcceptResult(
            updatedParentSession = updatedParent,
            linkedAddOnRecord = linkedAddOn,
            newChildStops = newStops,
            allStops = baseStops + newStops
        )
    }

    fun declineAddOn(
        addOnOffer: OfferEntity,
        now: Long = System.currentTimeMillis()
    ): OfferEntity {
        return addOnOffer.copy(
            isAddOn = true,
            parentSessionId = null,
            status = OfferStatus.DECLINED,
            outcomeVerifiedAt = now
        )
    }

    fun formatAddOnSummary(addOn: OfferEntity): String =
        String.format(
            Locale.US,
            "+$%.2f • +%.1f mi • +%dm (+%d stop)",
            addOn.offeredPayout,
            addOn.listedMileage,
            addOn.estimatedMinutes,
            addOn.dropoffCount
        )
}
