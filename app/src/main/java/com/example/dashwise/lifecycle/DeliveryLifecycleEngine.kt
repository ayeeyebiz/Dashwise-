package com.example.dashwise.lifecycle

import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.model.DeliveryWorkflowType
import com.example.dashwise.model.OfferStatus

enum class CompletionEvidenceKind {
    PICKUP_RECEIPT_SCAN,
    DROPOFF_PHOTO_ONLY,
    DROPOFF_PHOTO_CORROBORATED,
    HANDOFF_CONFIRMED,
    CUSTOMER_PIN_VERIFIED,
    CUSTOMER_SIGNATURE_VERIFIED,
    EARNINGS_RECEIPT_CONFIRMED
}

data class CompletionEvidence(
    val kind: CompletionEvidenceKind,
    val corroboratedByPlatformCompletion: Boolean = false,
    val identityOrEligibilityChecked: Boolean = false,
    val pinVerifiedByPlatform: Boolean = false,
    val signatureSubmittedByPlatform: Boolean = false,
    val evidenceKey: String = "ev_${System.currentTimeMillis()}",
    val observedAt: Long = System.currentTimeMillis()
)

data class LifecycleTransitionResult(
    val updatedOffer: OfferEntity,
    val transitioned: Boolean,
    val eventType: String,
    val details: String
)

/**
 * Manages the full DoorDash/delivery lifecycle progression while strictly enforcing:
 * - Pickup receipt scans are NEVER delivery completion.
 * - Drop-off photo alone is NOT completion unless independently corroborated.
 * - PIN, signature, and ID/eligibility checks are NEVER bypassed.
 * - Automatic merchant wait stopwatch from arrival to verified pickup.
 */
class DeliveryLifecycleEngine {

    fun transitionTo(
        offer: OfferEntity,
        targetStatus: OfferStatus,
        now: Long = System.currentTimeMillis()
    ): LifecycleTransitionResult {
        var updated = offer.copy(status = targetStatus)
        var eventType = targetStatus.name
        var details = "Transitioned to ${targetStatus.label}"

        when (targetStatus) {
            OfferStatus.ARRIVED_AT_MERCHANT -> {
                if (updated.arrivedAtMerchantAt == null) {
                    updated = updated.copy(arrivedAtMerchantAt = now)
                    details = "Merchant waiting stopwatch started"
                }
            }
            OfferStatus.PICKUP_COMPLETED -> {
                val arrived = updated.arrivedAtMerchantAt
                val waitSec = if (arrived != null && now >= arrived) {
                    ((now - arrived) / 1000L).toInt().coerceAtLeast(0)
                } else {
                    updated.merchantWaitSeconds
                }
                updated = updated.copy(
                    pickedUpAt = now,
                    merchantWaitSeconds = waitSec
                )
                eventType = "PICKED_UP"
                details = if (waitSec != null) "Pickup verified (wait ${waitSec}s)" else "Pickup verified"
            }
            OfferStatus.COMPLETED -> {
                val startRef = offer.outcomeVerifiedAt ?: offer.createdAt
                val actualMins = (((now - startRef) / 60_000L).toInt()).coerceAtLeast(1)
                updated = updated.copy(
                    completedAt = now,
                    actualMinutes = offer.actualMinutes ?: actualMins
                )
                eventType = "COMPLETED"
                details = "Delivery completed"
            }
            else -> Unit
        }

        return LifecycleTransitionResult(
            updatedOffer = updated,
            transitioned = true,
            eventType = eventType,
            details = details
        )
    }

    /**
     * Validates completion evidence against the workflow type.
     * Never stores raw PINs, signatures, or photos — only verified boolean states.
     */
    fun validateAndApplyCompletionEvidence(
        offer: OfferEntity,
        workflowType: DeliveryWorkflowType,
        evidence: CompletionEvidence
    ): LifecycleTransitionResult {
        // Rule 1: A pickup receipt scan is NEVER delivery completion
        if (evidence.kind == CompletionEvidenceKind.PICKUP_RECEIPT_SCAN) {
            return LifecycleTransitionResult(
                updatedOffer = offer.copy(status = OfferStatus.PICKUP_VERIFICATION),
                transitioned = false,
                eventType = "PICKUP_RECEIPT_ONLY",
                details = "Pickup receipt scan recorded — not delivery completion"
            )
        }

        // Rule 2: Photo confirmation alone is NOT proof unless independently corroborated
        if (evidence.kind == CompletionEvidenceKind.DROPOFF_PHOTO_ONLY && !evidence.corroboratedByPlatformCompletion) {
            return LifecycleTransitionResult(
                updatedOffer = offer.copy(status = OfferStatus.DROPOFF_VERIFICATION),
                transitioned = false,
                eventType = "PHOTO_AWAITING_CORROBORATION",
                details = "Drop-off photo observed; awaiting independent completion corroboration"
            )
        }

        // Rule 3: Enforce workflow-specific verification requirements without bypassing
        val isValidForWorkflow = when (workflowType) {
            DeliveryWorkflowType.PHOTO_DELIVERY ->
                (evidence.kind == CompletionEvidenceKind.DROPOFF_PHOTO_CORROBORATED && evidence.corroboratedByPlatformCompletion) ||
                    evidence.kind == CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED

            DeliveryWorkflowType.HANDOFF_DELIVERY ->
                (evidence.kind == CompletionEvidenceKind.HANDOFF_CONFIRMED && evidence.corroboratedByPlatformCompletion) ||
                    evidence.kind == CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED

            DeliveryWorkflowType.PIN_DELIVERY ->
                evidence.kind == CompletionEvidenceKind.CUSTOMER_PIN_VERIFIED &&
                    evidence.pinVerifiedByPlatform &&
                    evidence.corroboratedByPlatformCompletion

            DeliveryWorkflowType.SIGNATURE_DELIVERY ->
                evidence.kind == CompletionEvidenceKind.CUSTOMER_SIGNATURE_VERIFIED &&
                    evidence.identityOrEligibilityChecked &&
                    evidence.signatureSubmittedByPlatform &&
                    evidence.corroboratedByPlatformCompletion

            DeliveryWorkflowType.STANDARD, DeliveryWorkflowType.SHOPPING_CHECKOUT ->
                evidence.corroboratedByPlatformCompletion ||
                    evidence.kind == CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED
        }

        if (!isValidForWorkflow) {
            return LifecycleTransitionResult(
                updatedOffer = offer.copy(status = OfferStatus.DROPOFF_VERIFICATION),
                transitioned = false,
                eventType = "COMPLETION_EVIDENCE_INSUFFICIENT",
                details = "Workflow ${workflowType.label} requires verified platform completion evidence"
            )
        }

        return transitionTo(offer, OfferStatus.COMPLETED, evidence.observedAt)
    }

    /**
     * Safely resets a stale active delivery when the driver confirms no delivery is active.
     * Marks it NEEDS_REVIEW without deleting any financial records.
     */
    fun resetStaleActiveDelivery(
        offer: OfferEntity,
        now: Long = System.currentTimeMillis()
    ): LifecycleTransitionResult {
        val updated = offer.copy(
            status = OfferStatus.NEEDS_REVIEW,
            notes = if (offer.notes.isBlank()) {
                "Reset from stale active tracking by driver"
            } else {
                "${offer.notes} | Reset from stale active tracking"
            }
        )
        return LifecycleTransitionResult(
            updatedOffer = updated,
            transitioned = true,
            eventType = "STALE_RESET",
            details = "Driver confirmed no active delivery; moved to Needs Review"
        )
    }
}
