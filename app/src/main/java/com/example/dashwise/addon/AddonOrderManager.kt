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
    val projectedCombinedPayout: Double,
    val projectedCombinedMileage: Double,
    val projectedCombinedDropoffs: Int
)

data class AddOnAcceptResult(
    val updatedParentSession: OfferEntity,
    val linkedAddOnRecord: OfferEntity,
    val newChildStops: List<DeliveryStopEntity>
)

/**
 * Handles incremental add-on offers while a delivery session is active:
 * - Evaluates add-on using incremental payout, mileage, duration, and workload.
 * - Preserves BOTH original session and add-on as distinct records.
 * - Links accepted add-ons to the active parent session without double-counting payout/mileage.
 * - Supports same-store, different-store, multiple add-ons, shopping add-ons, and add-ons to stacks.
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
                daiAdjustedMinutesDelta = daiDeltaMinutes
            ),
            profile = profile,
            applyAdaptiveDelta = applyAdaptiveDelta
        )

        return AddOnEvaluation(
            isSameStore = isSameStore,
            incrementalRating = incrementalRating,
            projectedCombinedPayout = activeParent.offeredPayout + addOnPay,
            projectedCombinedMileage = activeParent.listedMileage + addOnMiles,
            projectedCombinedDropoffs = activeParent.dropoffCount + parsedAddOn.dropoffCount
        )
    }

    fun acceptAddOn(
        activeParent: OfferEntity,
        existingStops: List<DeliveryStopEntity>,
        addOnOffer: OfferEntity,
        profile: RuleProfileEntity?,
        now: Long = System.currentTimeMillis()
    ): AddOnAcceptResult {
        val isSameStore = activeParent.merchantName.equals(addOnOffer.merchantName, ignoreCase = true)
        val combinedPayout = activeParent.offeredPayout + addOnOffer.offeredPayout
        val combinedMileage = activeParent.listedMileage + addOnOffer.listedMileage
        val combinedMinutes = activeParent.estimatedMinutes + addOnOffer.estimatedMinutes
        val combinedPickups = if (isSameStore) activeParent.pickupCount else activeParent.pickupCount + addOnOffer.pickupCount
        val combinedDropoffs = activeParent.dropoffCount + addOnOffer.dropoffCount
        val combinedShoppingItems = activeParent.shoppingItemCount + addOnOffer.shoppingItemCount
        val combinedShoppingUnits = activeParent.shoppingUnitCount + addOnOffer.shoppingUnitCount
        val isMixed = activeParent.isMixedStack || (activeParent.isShopping != addOnOffer.isShopping)

        val combinedMerchantLabel = if (isSameStore || activeParent.merchantName.contains(addOnOffer.merchantName, ignoreCase = true)) {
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

        val newStops = stackedManager.appendStopsForAddOn(
            parentId = activeParent.id,
            existingStops = existingStops,
            addOnOffer = linkedAddOn
        )

        return AddOnAcceptResult(
            updatedParentSession = updatedParent,
            linkedAddOnRecord = linkedAddOn,
            newChildStops = newStops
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
