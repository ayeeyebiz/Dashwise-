package com.example.dashwise.stacked

import com.example.dashwise.data.db.DeliveryStopEntity
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.lifecycle.CompletionEvidence
import com.example.dashwise.lifecycle.DeliveryLifecycleEngine
import com.example.dashwise.model.DeliveryWorkflowType
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.StopStatus
import java.util.UUID

data class StackedProgressSummary(
    val deliveredCount: Int,
    val canceledCount: Int,
    val totalCount: Int,
    val allResolved: Boolean,
    val parentShouldComplete: Boolean,
    val parentShouldCancel: Boolean
) {
    val progressText: String get() = "$deliveredCount/$totalCount completed"
}

data class StopUpdateResult(
    val updatedParent: OfferEntity,
    val updatedStops: List<DeliveryStopEntity>,
    val progress: StackedProgressSummary,
    val duplicateEvidenceIgnored: Boolean,
    val eventType: String,
    val details: String
)

/**
 * Manages multi-customer stacked delivery sessions (2-customer, 3-customer, mixed restaurant + shopping).
 * - Tracks each child customer stop independently (0/2 -> 1/2 -> 2/2).
 * - Never marks parent order completed after the first customer delivery.
 * - Deduplicates repeated screenshots of the same customer stop via evidenceKey.
 */
class StackedOrderManager(
    private val lifecycleEngine: DeliveryLifecycleEngine = DeliveryLifecycleEngine()
) {
    fun createInitialStopsForSession(
        parent: OfferEntity,
        stopMerchants: List<String>,
        customerLabels: List<String>,
        isMixedShoppingAndRestaurant: Boolean = parent.isMixedStack
    ): List<DeliveryStopEntity> {
        val count = parent.dropoffCount.coerceAtLeast(1)
        return (1..count).map { index ->
            val merchant = stopMerchants.getOrElse(index - 1) {
                stopMerchants.firstOrNull() ?: parent.merchantName
            }
            val label = customerLabels.getOrElse(index - 1) { "Customer $index" }
            val isShoppingStop = if (isMixedShoppingAndRestaurant) {
                merchant.lowercase().let { m ->
                    m.contains("target") || m.contains("walgreens") || m.contains("cvs") ||
                        m.contains("safeway") || m.contains("grocery") || m.contains("shop") || index == 1
                }
            } else {
                parent.isShopping
            }
            DeliveryStopEntity(
                id = "stop_${parent.id}_$index",
                sessionId = parent.id,
                stopIndex = index,
                merchantName = merchant,
                customerLabel = label,
                isShoppingStop = isShoppingStop,
                shoppingItemCount = if (isShoppingStop) parent.shoppingItemCount else 0,
                workflowType = if (isShoppingStop) DeliveryWorkflowType.SHOPPING_CHECKOUT else parent.workflowType,
                status = if (index == 1) StopStatus.IN_PROGRESS else StopStatus.PENDING,
                sourceOfferId = parent.id
            )
        }
    }

    fun appendStopsForAddOn(
        parentId: String,
        existingStops: List<DeliveryStopEntity>,
        addOnOffer: OfferEntity
    ): List<DeliveryStopEntity> {
        val nextStartIndex = (existingStops.maxOfOrNull { it.stopIndex } ?: 0) + 1
        val count = addOnOffer.dropoffCount.coerceAtLeast(1)
        return (0 until count).map { offset ->
            val idx = nextStartIndex + offset
            DeliveryStopEntity(
                id = "stop_${parentId}_${UUID.randomUUID().toString().take(6)}",
                sessionId = parentId,
                stopIndex = idx,
                merchantName = addOnOffer.merchantName,
                customerLabel = "Customer $idx",
                isShoppingStop = addOnOffer.isShopping,
                shoppingItemCount = addOnOffer.shoppingItemCount,
                workflowType = addOnOffer.workflowType,
                status = StopStatus.PENDING,
                sourceOfferId = addOnOffer.id
            )
        }
    }

    fun computeProgress(stops: List<DeliveryStopEntity>): StackedProgressSummary {
        val total = stops.size
        val delivered = stops.count { it.status == StopStatus.DELIVERED }
        val canceled = stops.count { it.status == StopStatus.CANCELED }
        val resolved = stops.all { it.status.isTerminal() }
        val shouldComplete = total > 0 && resolved && delivered > 0
        val shouldCancel = total > 0 && resolved && delivered == 0 && canceled == total
        return StackedProgressSummary(
            deliveredCount = delivered,
            canceledCount = canceled,
            totalCount = total,
            allResolved = resolved,
            parentShouldComplete = shouldComplete,
            parentShouldCancel = shouldCancel
        )
    }

    fun markStopDelivered(
        parent: OfferEntity,
        stops: List<DeliveryStopEntity>,
        stopId: String,
        evidence: CompletionEvidence
    ): StopUpdateResult {
        val target = stops.firstOrNull { it.id == stopId }
            ?: return StopUpdateResult(
                updatedParent = parent,
                updatedStops = stops,
                progress = computeProgress(stops),
                duplicateEvidenceIgnored = false,
                eventType = "STOP_NOT_FOUND",
                details = "Stop not found"
            )

        // Prevent repeated screenshots of the same customer from double-incrementing completion
        if (target.status == StopStatus.DELIVERED ||
            (target.evidenceKey != null && target.evidenceKey == evidence.evidenceKey) ||
            stops.any { it.evidenceKey != null && it.evidenceKey == evidence.evidenceKey }
        ) {
            return StopUpdateResult(
                updatedParent = parent,
                updatedStops = stops,
                progress = computeProgress(stops),
                duplicateEvidenceIgnored = true,
                eventType = "DUPLICATE_STOP_EVIDENCE_IGNORED",
                details = "Duplicate completion screenshot for ${target.customerLabel} ignored"
            )
        }

        // Validate evidence against stop workflow without bypassing PIN/signature/photo corroboration
        val check = lifecycleEngine.validateAndApplyCompletionEvidence(
            offer = parent,
            workflowType = target.workflowType,
            evidence = evidence
        )
        if (!check.transitioned) {
            return StopUpdateResult(
                updatedParent = parent,
                updatedStops = stops,
                progress = computeProgress(stops),
                duplicateEvidenceIgnored = false,
                eventType = check.eventType,
                details = check.details
            )
        }

        // Mark this stop delivered and advance next PENDING stop to IN_PROGRESS
        var promotedNext = false
        val updatedStops = stops.map { stop ->
            when {
                stop.id == stopId -> stop.copy(
                    status = StopStatus.DELIVERED,
                    evidenceKey = evidence.evidenceKey,
                    completedAt = evidence.observedAt
                )
                !promotedNext && stop.status == StopStatus.PENDING -> {
                    promotedNext = true
                    stop.copy(status = StopStatus.IN_PROGRESS)
                }
                else -> stop
            }
        }

        val progress = computeProgress(updatedStops)
        val updatedParent = if (progress.parentShouldComplete) {
            lifecycleEngine.transitionTo(parent, OfferStatus.COMPLETED, evidence.observedAt).updatedOffer
        } else {
            // Never mark parent completed after partial stacked completion
            parent.copy(status = OfferStatus.TRAVELING_TO_CUSTOMER)
        }

        return StopUpdateResult(
            updatedParent = updatedParent,
            updatedStops = updatedStops,
            progress = progress,
            duplicateEvidenceIgnored = false,
            eventType = if (progress.parentShouldComplete) "STACKED_COMPLETED" else "STOP_DELIVERED",
            details = "${target.customerLabel} verified (${progress.progressText})"
        )
    }

    fun markStopCanceled(
        parent: OfferEntity,
        stops: List<DeliveryStopEntity>,
        stopId: String,
        now: Long = System.currentTimeMillis()
    ): StopUpdateResult {
        var promotedNext = false
        val updatedStops = stops.map { stop ->
            when {
                stop.id == stopId -> stop.copy(status = StopStatus.CANCELED)
                !promotedNext && stop.status == StopStatus.PENDING -> {
                    promotedNext = true
                    stop.copy(status = StopStatus.IN_PROGRESS)
                }
                else -> stop
            }
        }
        val progress = computeProgress(updatedStops)
        val updatedParent = when {
            progress.parentShouldCancel -> parent.copy(status = OfferStatus.CANCELED)
            progress.parentShouldComplete -> lifecycleEngine.transitionTo(parent, OfferStatus.COMPLETED, now).updatedOffer
            else -> parent
        }
        return StopUpdateResult(
            updatedParent = updatedParent,
            updatedStops = updatedStops,
            progress = progress,
            duplicateEvidenceIgnored = false,
            eventType = "STOP_CANCELED",
            details = "Individual stop canceled (${progress.progressText})"
        )
    }
}
