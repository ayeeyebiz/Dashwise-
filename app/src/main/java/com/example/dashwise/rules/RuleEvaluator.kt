package com.example.dashwise.rules

import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.model.AutomationDecisionAction
import com.example.dashwise.model.AutomationMode
import com.example.dashwise.model.BlockedMerchant
import com.example.dashwise.parser.ParsedOffer
import com.example.dashwise.rating.SmartRatingEngine
import com.example.dashwise.rating.SmartRatingResult
import java.util.Locale

data class RuleEvaluationResult(
    val passedHardLimits: Boolean,
    val passedAcceptRules: Boolean,
    val triggeredDeclineRule: Boolean,
    val recommendedAction: AutomationDecisionAction,
    val decisionLabel: String,
    val reasons: List<String>,
    val isBlockedMerchant: Boolean = false
)

/**
 * Evaluates parsed offers and Smart Rating scores against a RuleProfile (Steps 13, 15, 16, 18).
 *
 * Core safety invariants:
 * - Unverified, ambiguous, or withheld offers ALWAYS block automated actions.
 * - Default thresholds: 80–100 eligible for Auto Accept, 70–79 Manual Review, 0–69 eligible for Auto Decline.
 * - Auto Accept requires passing Smart Rules AND all configured acceptance filters.
 * - Auto Decline requires a rejection boundary failure — never auto-declines manual-review offers (70–79).
 * - Rejection ALWAYS takes priority when acceptance and rejection filters conflict.
 * - Blank/null optional filters are disabled.
 * - Add-ons default to Manual Review until reliably associated with an active delivery session.
 */
class RuleEvaluator {

    companion object {
        const val DEFAULT_AUTO_ACCEPT_SCORE = SmartRatingEngine.DEFAULT_AUTO_ACCEPT_SCORE // 80
        const val DEFAULT_AUTO_DECLINE_BELOW_SCORE = SmartRatingEngine.DEFAULT_AUTO_DECLINE_BELOW_SCORE // 70
    }

    fun evaluate(
        parsed: ParsedOffer,
        rating: SmartRatingResult,
        profile: RuleProfileEntity,
        effectiveMode: AutomationMode,
        isReliablyLinkedAddOn: Boolean = false,
        blockedMerchants: List<BlockedMerchant> = emptyList(),
        projectedCombinedRating: SmartRatingResult? = null
    ): RuleEvaluationResult {
        val reasons = mutableListOf<String>()

        // Check blocked merchant list (also checks every pickup store on stacked orders)
        val matchedBlockedMerchant = if (blockedMerchants.isNotEmpty()) {
            val candidates = (listOf(parsed.merchantName) + parsed.stopMerchants)
                .filter { it.isNotBlank() && !it.equals("Unknown Merchant", ignoreCase = true) }
            blockedMerchants.firstOrNull { rule -> candidates.any { rule.matches(it) } }
        } else {
            null
        }

        // Safety gate: never dispatch automated actions on unverified, missing, or withheld offers
        if (!parsed.isEconomicsValid || rating.isRatingWithheld) {
            parsed.payoutHoldReason?.let { reasons.add(it) }
            parsed.mileageHoldReason?.let { reasons.add(it) }
            rating.withheldReason?.let { if (it !in reasons) reasons.add(it) }
            return RuleEvaluationResult(
                passedHardLimits = false,
                passedAcceptRules = false,
                triggeredDeclineRule = false,
                recommendedAction = AutomationDecisionAction.HOLD_FOR_VERIFICATION,
                decisionLabel = "Hold — Verify Offer",
                reasons = reasons
            )
        }

        val payout = parsed.offeredPayout!!
        val listedMiles = parsed.listedMileage!!
        val autoAcceptThreshold = profile.autoAcceptMinScore.coerceIn(0, 100)
        val autoDeclineBelow = profile.autoDeclineBelowScore.coerceIn(0, 100)

        var hardPass = true
        var acceptPass = true
        var declineTriggered = false

        // 1. Evaluate optional custom filters (Step 16 — null/blank = disabled)
        profile.filterMinPayout?.let { minPay ->
            if (payout < minPay && !parsed.isAddOn) {
                hardPass = false
                acceptPass = false
                declineTriggered = true
                reasons.add(String.format(Locale.US, "Payout $%.2f below min filter ($%.2f)", payout, minPay))
            }
        }
        profile.filterMinEffectiveHourly?.let { minHr ->
            if (rating.estimatedHourly < minHr) {
                hardPass = false
                acceptPass = false
                declineTriggered = true
                reasons.add(String.format(Locale.US, "Effective hourly $%.2f/hr below min filter ($%.2f/hr)", rating.estimatedHourly, minHr))
            }
        }
        profile.filterMinEffectiveDpm?.let { minDpm ->
            if (rating.dollarsPerMile < minDpm) {
                hardPass = false
                acceptPass = false
                declineTriggered = true
                reasons.add(String.format(Locale.US, "Effective $%.2f/mi below min filter ($%.2f/mi)", rating.dollarsPerMile, minDpm))
            }
        }
        profile.filterMaxListedDistance?.let { maxDist ->
            if (listedMiles > maxDist) {
                hardPass = false
                acceptPass = false
                declineTriggered = true
                reasons.add(String.format(Locale.US, "Listed distance %.1f mi exceeds max filter (%.1f mi)", listedMiles, maxDist))
            }
        }
        profile.filterMaxListedDuration?.let { maxDur ->
            if (parsed.estimatedMinutes > maxDur) {
                hardPass = false
                acceptPass = false
                declineTriggered = true
                reasons.add("Listed duration ${parsed.estimatedMinutes}m exceeds max filter (${maxDur}m)")
            }
        }
        if (parsed.isShopping) {
            profile.filterMaxShoppingItems?.let { maxItems ->
                if (parsed.shoppingItemCount > maxItems) {
                    hardPass = false
                    acceptPass = false
                    declineTriggered = true
                    reasons.add("Shopping items (${parsed.shoppingItemCount}) exceed max filter ($maxItems)")
                }
            }
        }

        // 2. Smart Rules passing check (Step 13)
        if (!rating.passesSmartRules) {
            acceptPass = false
            rating.explanationReasons.forEach { if (it !in reasons) reasons.add(it) }
        }

        // 3. Score thresholds (Step 15):
        //    80–100: Eligible for Auto Accept
        //    70–79: Manual Review (NEVER auto-decline purely for missing auto-accept score!)
        //    0–69 (< autoDeclineBelow): Eligible for Auto Decline
        if (rating.score < autoAcceptThreshold) {
            acceptPass = false
            if (rating.score >= autoDeclineBelow) {
                reasons.add("Score ${rating.score} is in manual review range ($autoDeclineBelow–${autoAcceptThreshold - 1})")
            }
        }
        if (rating.score < autoDeclineBelow) {
            declineTriggered = true
            reasons.add("Smart Rating ${rating.score} is below Auto Decline threshold ($autoDeclineBelow)")
        }
        if (rating.exceededMaxShoppingDuration) {
            hardPass = false
            acceptPass = false
            declineTriggered = true
        }

        // 3b. Protect active order's acceptance rating from add-ons that drag combined score below threshold
        if (isReliablyLinkedAddOn &&
            projectedCombinedRating != null &&
            !projectedCombinedRating.isRatingWithheld &&
            projectedCombinedRating.score < autoAcceptThreshold
        ) {
            acceptPass = false
            declineTriggered = true
            reasons.add(
                "Combined stack score ${projectedCombinedRating.score} drops below Auto Accept threshold ($autoAcceptThreshold) — declining add-on to protect rating"
            )
        }

        // 0. Blocked merchant always overrides Smart Rating & acceptance
        if (matchedBlockedMerchant != null) {
            hardPass = false
            acceptPass = false
            declineTriggered = true
            reasons.add(0, "Blocked merchant: ${matchedBlockedMerchant.name}")
        }

        // Step 18: Keep unlinked add-ons in manual review by default
        val addOnRequiresManualReview = parsed.isAddOn && !isReliablyLinkedAddOn
        if (addOnRequiresManualReview) {
            reasons.add("Add-on held in manual review until linked to active delivery")
        }

        // Step 15: Rejection takes priority over Acceptance if both conflict
        val eligibleForAutoAccept = hardPass && acceptPass && !declineTriggered && !addOnRequiresManualReview
        val eligibleForAutoDecline = declineTriggered && (!addOnRequiresManualReview || matchedBlockedMerchant != null)

        if (eligibleForAutoAccept && reasons.isEmpty()) {
            reasons.add("Passed Smart Rules & meets Auto Accept threshold (${rating.score} ≥ $autoAcceptThreshold)")
        }

        // Separate Auto Accept / Auto Decline switches (disabled until explicitly enabled!)
        // Read-only platforms (Uber Eats and Shipt) are rating-only: driver manually acts inside those apps
        val isRatingOnlyPlatform = !parsed.platform.supportsAutoTap
        val modeAllowsAccept = effectiveMode == AutomationMode.AUTO_ACCEPT || effectiveMode == AutomationMode.FULL_AUTOMATION
        val modeAllowsDecline = effectiveMode == AutomationMode.AUTO_DECLINE || effectiveMode == AutomationMode.FULL_AUTOMATION
        val blockedRequestsAutoDecline = matchedBlockedMerchant?.autoDecline == true &&
            effectiveMode != AutomationMode.PAUSED &&
            effectiveMode != AutomationMode.MONITORING_ONLY
        val canAutoAccept = !isRatingOnlyPlatform && modeAllowsAccept && profile.autoAcceptEnabled
        val canAutoDecline = !isRatingOnlyPlatform && (
            (modeAllowsDecline && profile.autoDeclineEnabled) || blockedRequestsAutoDecline
            )

        val action = when {
            isRatingOnlyPlatform || effectiveMode == AutomationMode.PAUSED || effectiveMode == AutomationMode.MONITORING_ONLY ->
                AutomationDecisionAction.NONE
            eligibleForAutoDecline && canAutoDecline ->
                AutomationDecisionAction.AUTO_DECLINE
            eligibleForAutoAccept && canAutoAccept ->
                AutomationDecisionAction.AUTO_ACCEPT
            else ->
                AutomationDecisionAction.NONE
        }

        val decisionLabel = when {
            matchedBlockedMerchant != null && isRatingOnlyPlatform -> "Blocked (${parsed.platform.displayName})"
            matchedBlockedMerchant != null && action == AutomationDecisionAction.AUTO_DECLINE -> "Blocked • Auto Decline"
            matchedBlockedMerchant != null -> "Blocked"
            isRatingOnlyPlatform -> "Rating Only"
            addOnRequiresManualReview -> "Manual Review (Add-On)"
            eligibleForAutoDecline -> if (action == AutomationDecisionAction.AUTO_DECLINE) "Auto Decline" else "Reject"
            eligibleForAutoAccept -> if (action == AutomationDecisionAction.AUTO_ACCEPT) "Auto Accept" else "Accept"
            else -> "Manual Review"
        }

        return RuleEvaluationResult(
            passedHardLimits = hardPass,
            passedAcceptRules = eligibleForAutoAccept,
            triggeredDeclineRule = declineTriggered,
            recommendedAction = action,
            decisionLabel = decisionLabel,
            reasons = reasons.distinct(),
            isBlockedMerchant = matchedBlockedMerchant != null
        )
    }
}
