package com.example.dashwise.rules

import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.model.AutomationDecisionAction
import com.example.dashwise.model.AutomationMode
import com.example.dashwise.parser.ParsedOffer
import com.example.dashwise.rating.SmartRatingResult

data class RuleEvaluationResult(
    val passedHardLimits: Boolean,
    val passedAcceptRules: Boolean,
    val triggeredDeclineRule: Boolean,
    val recommendedAction: AutomationDecisionAction,
    val reasons: List<String>
)

/**
 * Evaluates parsed offers and Smart Rating scores against a RuleProfile.
 * - When profile.useCustomRules == false, restores default intelligent engine thresholds.
 * - Hard limits can NEVER be overridden by Adaptive Intelligence.
 */
class RuleEvaluator {

    companion object {
        const val DEFAULT_AUTO_ACCEPT_SCORE = 80
        const val DEFAULT_AUTO_DECLINE_SCORE = 55
    }

    fun evaluate(
        parsed: ParsedOffer,
        rating: SmartRatingResult,
        profile: RuleProfileEntity,
        effectiveMode: AutomationMode
    ): RuleEvaluationResult {
        val reasons = mutableListOf<String>()

        if (!parsed.isEconomicsValid) {
            parsed.payoutHoldReason?.let { reasons.add(it) }
            parsed.mileageHoldReason?.let { reasons.add(it) }
            return RuleEvaluationResult(
                passedHardLimits = false,
                passedAcceptRules = false,
                triggeredDeclineRule = false,
                recommendedAction = AutomationDecisionAction.HOLD_FOR_VERIFICATION,
                reasons = reasons
            )
        }

        val payout = parsed.offeredPayout!!
        val miles = parsed.listedMileage!!

        var hardPass = true
        var acceptPass = true
        var declineTriggered = false

        if (!profile.useCustomRules) {
            // Default intelligent Smart Rating evaluation
            if (rating.score >= DEFAULT_AUTO_ACCEPT_SCORE) {
                reasons.add("Smart Rating ${rating.score} meets default accept threshold ($DEFAULT_AUTO_ACCEPT_SCORE)")
            } else {
                acceptPass = false
            }
            if (rating.score <= DEFAULT_AUTO_DECLINE_SCORE) {
                declineTriggered = true
                reasons.add("Smart Rating ${rating.score} below default threshold ($DEFAULT_AUTO_DECLINE_SCORE)")
            }
        } else if (parsed.isShopping) {
            // Shopping rule section
            if (payout < profile.shoppingMinPayout) {
                hardPass = false
                declineTriggered = true
                reasons.add("Payout below shopping min ($${"%.2f".format(profile.shoppingMinPayout)})")
            }
            if (miles > profile.shoppingMaxMileage) {
                hardPass = false
                declineTriggered = true
                reasons.add("Mileage exceeds shopping max (${"%.1f".format(profile.shoppingMaxMileage)} mi)")
            }
            if (parsed.shoppingItemCount > profile.shoppingMaxItemCount) {
                hardPass = false
                declineTriggered = true
                reasons.add("Items (${parsed.shoppingItemCount}) exceed max (${profile.shoppingMaxItemCount})")
            }
            if (parsed.shoppingUnitCount > profile.shoppingMaxUnitCount) {
                hardPass = false
                declineTriggered = true
                reasons.add("Units (${parsed.shoppingUnitCount}) exceed max (${profile.shoppingMaxUnitCount})")
            }
            if (parsed.estimatedMinutes > profile.shoppingMaxDuration) {
                hardPass = false
                declineTriggered = true
                reasons.add("Duration (${parsed.estimatedMinutes}m) exceeds max (${profile.shoppingMaxDuration}m)")
            }
            if (rating.score < profile.deliveryMinSmartRating) {
                acceptPass = false
                declineTriggered = true
                reasons.add("Smart Rating ${rating.score} < min (${profile.deliveryMinSmartRating})")
            }
            if (!hardPass) acceptPass = false
        } else {
            // Delivery rule section
            if (payout < profile.deliveryMinPayout && !parsed.isAddOn) {
                hardPass = false
                declineTriggered = true
                reasons.add("Payout below min ($${"%.2f".format(profile.deliveryMinPayout)})")
            }
            if (miles > profile.deliveryMaxDistance) {
                hardPass = false
                declineTriggered = true
                reasons.add("Distance (${"%.1f".format(miles)} mi) exceeds max (${"%.1f".format(profile.deliveryMaxDistance)} mi)")
            }
            if (parsed.estimatedMinutes > profile.deliveryMaxDuration) {
                hardPass = false
                declineTriggered = true
                reasons.add("Duration (${parsed.estimatedMinutes}m) exceeds max (${profile.deliveryMaxDuration}m)")
            }
            if (parsed.pickupCount > profile.deliveryMaxPickups) {
                hardPass = false
                declineTriggered = true
                reasons.add("Pickups (${parsed.pickupCount}) exceed max (${profile.deliveryMaxPickups})")
            }
            if (parsed.dropoffCount > profile.deliveryMaxDropoffs) {
                hardPass = false
                declineTriggered = true
                reasons.add("Drop-offs (${parsed.dropoffCount}) exceed max (${profile.deliveryMaxDropoffs})")
            }
            if (rating.score < profile.deliveryMinSmartRating) {
                acceptPass = false
                declineTriggered = true
                reasons.add("Smart Rating ${rating.score} < min (${profile.deliveryMinSmartRating})")
            }
            if (!hardPass) acceptPass = false
        }

        val canAutoAccept = effectiveMode in setOf(AutomationMode.AUTO_ACCEPT, AutomationMode.FULL_AUTOMATION) &&
            (profile.autoAcceptEnabled || effectiveMode == AutomationMode.FULL_AUTOMATION || effectiveMode == AutomationMode.AUTO_ACCEPT)

        val canAutoDecline = effectiveMode in setOf(AutomationMode.AUTO_DECLINE, AutomationMode.FULL_AUTOMATION) &&
            (profile.autoDeclineEnabled || effectiveMode == AutomationMode.FULL_AUTOMATION || effectiveMode == AutomationMode.AUTO_DECLINE)

        val action = when {
            effectiveMode == AutomationMode.PAUSED || effectiveMode == AutomationMode.MONITORING_ONLY ->
                AutomationDecisionAction.NONE
            hardPass && acceptPass && canAutoAccept ->
                AutomationDecisionAction.AUTO_ACCEPT
            declineTriggered && canAutoDecline ->
                AutomationDecisionAction.AUTO_DECLINE
            else ->
                AutomationDecisionAction.NONE
        }

        return RuleEvaluationResult(
            passedHardLimits = hardPass,
            passedAcceptRules = hardPass && acceptPass,
            triggeredDeclineRule = declineTriggered,
            recommendedAction = action,
            reasons = reasons
        )
    }
}
