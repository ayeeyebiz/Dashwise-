package com.example.dashwise.automation

import com.example.dashwise.capture.CapturedControlNode
import com.example.dashwise.capture.CapturedScreenSnapshot
import com.example.dashwise.capture.PlatformAdapter
import com.example.dashwise.model.AutomationDecisionAction
import com.example.dashwise.model.OfferStatus
import kotlinx.coroutines.delay

enum class AutomationState {
    IDLE,
    PENDING_CANCELLATION_WINDOW,
    DISPATCHING_TAP,
    AWAITING_DECLINE_CONFIRMATION,
    VERIFYING_OUTCOME,
    VERIFIED_ACCEPTED,
    VERIFIED_DECLINED,
    CANCELLED_BY_USER,
    FAILED_STALE_OR_EXPIRED,
    OUTCOME_UNKNOWN_NEEDS_REVIEW
}

data class AutomationExecutionResult(
    val finalState: AutomationState,
    val resultingOfferStatus: OfferStatus,
    val decisionRequestedAt: Long,
    val nativeTapDispatchedAt: Long?,
    val confirmationDispatchedAt: Long?,
    val outcomeVerifiedAt: Long?,
    val dispatchCount: Int,
    val timelineEvents: List<Pair<String, String>>,
    val reason: String
)

/**
 * Abstraction for platform UI observation & single-dispatch interaction.
 */
interface PlatformActionBridge {
    suspend fun readCurrentSnapshot(): CapturedScreenSnapshot
    suspend fun dispatchTap(control: CapturedControlNode): Boolean
}

/**
 * Independent, single-dispatch automation state machine with strict safety guarantees:
 * - Binds every decision to the exact offer fingerprint (prevents stale accept/decline)
 * - Enforces a user-cancellable interval before dispatching any action
 * - Never dispatches more than once per action (no infinite retry loops)
 * - Supports DoorDash 2-step Decline -> Confirm Decline (waits for confirmation dialog to animate in)
 * - Supports Uber Driver Accept / Match and single-tap X / Close / Decline
 * - Uses two fresh readable foreground checks (1.5-2.5s apart) to verify decline exit
 * - Never treats blank screens, lost foreground, errors, or unrelated transitions as proof
 */
class AutomationStateMachine(
    private val cancellationIntervalMs: Long = 800L,
    private val declineVerificationIntervalMs: Long = 1_800L,
    private val transitionPollIntervalMs: Long = 250L,
    private val confirmDialogWaitMs: Long = 2_250L,
    private val acceptTransitionWaitMs: Long = 3_500L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    @Volatile
    private var cancelledOfferId: String? = null

    fun cancelPendingDecision(offerId: String) {
        cancelledOfferId = offerId
    }

    suspend fun executeDecision(
        offerId: String,
        expectedFingerprint: String,
        action: AutomationDecisionAction,
        adapter: PlatformAdapter,
        bridge: PlatformActionBridge,
        requireDeclineConfirmation: Boolean = true,
        requireAcceptanceVerification: Boolean = true,
        offerMerchantHint: String? = null,
        offerPayoutHint: Double? = null,
        onBeforeTapDispatch: (suspend () -> Unit)? = null,
        extractFingerprint: (CapturedScreenSnapshot) -> String?
    ): AutomationExecutionResult {
        val timeline = mutableListOf<Pair<String, String>>()
        val requestedAt = clock()
        cancelledOfferId = null

        if (action == AutomationDecisionAction.AUTO_ACCEPT && !adapter.supportsAutoAccept) {
            timeline += "ACCEPT_SKIPPED" to "${adapter.platform.displayName} does not use auto-accept"
            return AutomationExecutionResult(
                finalState = AutomationState.IDLE,
                resultingOfferStatus = OfferStatus.OFFER_VERIFIED,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = null,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = 0,
                timelineEvents = timeline,
                reason = "Auto-accept disabled for ${adapter.platform.displayName}"
            )
        }

        if (action == AutomationDecisionAction.AUTO_DECLINE && !adapter.supportsAutoDecline) {
            timeline += "DECLINE_SKIPPED" to "${adapter.platform.displayName} does not use auto-decline"
            return AutomationExecutionResult(
                finalState = AutomationState.IDLE,
                resultingOfferStatus = OfferStatus.OFFER_VERIFIED,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = null,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = 0,
                timelineEvents = timeline,
                reason = "Auto-decline disabled for ${adapter.platform.displayName}"
            )
        }

        if (action == AutomationDecisionAction.NONE || action == AutomationDecisionAction.HOLD_FOR_VERIFICATION) {
            return AutomationExecutionResult(
                finalState = AutomationState.IDLE,
                resultingOfferStatus = OfferStatus.OFFER_VERIFIED,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = null,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = 0,
                timelineEvents = timeline,
                reason = "No automated action scheduled"
            )
        }

        val eventPrefix = if (action == AutomationDecisionAction.AUTO_ACCEPT) "AUTO_ACCEPT" else "AUTO_DECLINE"
        timeline += eventPrefix to "Decision requested for offer"
        timeline += "${eventPrefix}_PENDING" to "Cancellation window started (${cancellationIntervalMs}ms)"

        if (cancellationIntervalMs > 0) {
            delay(cancellationIntervalMs)
        }

        if (cancelledOfferId == offerId) {
            timeline += "CANCELLED" to "Driver cancelled pending automation"
            return AutomationExecutionResult(
                finalState = AutomationState.CANCELLED_BY_USER,
                resultingOfferStatus = OfferStatus.OFFER_VERIFIED,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = null,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = 0,
                timelineEvents = timeline,
                reason = "Cancelled during countdown interval"
            )
        }

        // Confirm live foreground screen and current offer identity right before tap
        var preTapSnapshot = bridge.readCurrentSnapshot()
        if (!preTapSnapshot.isReadableForeground || preTapSnapshot.isBlankOrError || !adapter.matchesPackage(preTapSnapshot.packageName)) {
            timeline += "PRE_TAP_ABORT" to "Foreground window unavailable or left platform"
            return AutomationExecutionResult(
                finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = null,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = 0,
                timelineEvents = timeline,
                reason = "Foreground screen unreadable or platform not active"
            )
        }

        var currentFingerprint = extractFingerprint(preTapSnapshot)
        // If DoorDash/Uber briefly dropped the offer node mid-relayout right after the cancel window,
        // re-read once after a brief settle before aborting as stale.
        if (currentFingerprint == null && transitionPollIntervalMs > 0L) {
            delay(180L)
            val retrySnap = bridge.readCurrentSnapshot()
            if (retrySnap.isReadableForeground && !retrySnap.isBlankOrError && adapter.matchesPackage(retrySnap.packageName)) {
                preTapSnapshot = retrySnap
                currentFingerprint = extractFingerprint(retrySnap)
            }
        }
        if (currentFingerprint == null || currentFingerprint != expectedFingerprint) {
            timeline += "STALE_ABORT" to "Offer changed or expired before tap dispatch"
            return AutomationExecutionResult(
                finalState = AutomationState.FAILED_STALE_OR_EXPIRED,
                resultingOfferStatus = OfferStatus.NEEDS_REVIEW,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = null,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = 0,
                timelineEvents = timeline,
                reason = "Prevented stale action: active offer identity no longer matches"
            )
        }

        return when (action) {
            AutomationDecisionAction.AUTO_ACCEPT -> runAutoAccept(
                preTapSnapshot = preTapSnapshot,
                adapter = adapter,
                bridge = bridge,
                requestedAt = requestedAt,
                requireVerification = requireAcceptanceVerification,
                offerMerchantHint = offerMerchantHint,
                offerPayoutHint = offerPayoutHint,
                onBeforeTapDispatch = onBeforeTapDispatch,
                timeline = timeline
            )
            AutomationDecisionAction.AUTO_DECLINE -> runAutoDecline(
                preTapSnapshot = preTapSnapshot,
                expectedFingerprint = expectedFingerprint,
                adapter = adapter,
                bridge = bridge,
                requestedAt = requestedAt,
                requireDeclineConfirmation = requireDeclineConfirmation,
                onBeforeTapDispatch = onBeforeTapDispatch,
                extractFingerprint = extractFingerprint,
                timeline = timeline
            )
            else -> AutomationExecutionResult(
                finalState = AutomationState.IDLE,
                resultingOfferStatus = OfferStatus.OFFER_VERIFIED,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = null,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = 0,
                timelineEvents = timeline,
                reason = "No action"
            )
        }
    }

    private suspend fun runAutoAccept(
        preTapSnapshot: CapturedScreenSnapshot,
        adapter: PlatformAdapter,
        bridge: PlatformActionBridge,
        requestedAt: Long,
        requireVerification: Boolean,
        offerMerchantHint: String?,
        offerPayoutHint: Double?,
        onBeforeTapDispatch: (suspend () -> Unit)?,
        timeline: MutableList<Pair<String, String>>
    ): AutomationExecutionResult {
        var dispatchCount = 0
        var overlayHidden = false
        var workingSnapshot = preTapSnapshot
        var acceptControl = adapter.findAcceptControl(workingSnapshot)

        // Multi-step accept Step 1 (Shipt): when on the offer list, tap the offer card first to open order details
        if (acceptControl == null && adapter.expectsMultiStepAccept) {
            val cardControl = adapter.findOfferCardControl(
                snapshot = workingSnapshot,
                merchantHint = offerMerchantHint,
                payoutHint = offerPayoutHint
            )
            if (cardControl != null) {
                onBeforeTapDispatch?.invoke()
                overlayHidden = true
                val cardOk = bridge.dispatchTap(cardControl)
                dispatchCount += 1
                timeline += "TAP_CARD" to "Opened offer card once ('${cardControl.label}', id=${cardControl.controlId}, success=$cardOk)"
                if (!cardOk) {
                    return AutomationExecutionResult(
                        finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                        resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
                        decisionRequestedAt = requestedAt,
                        nativeTapDispatchedAt = clock(),
                        confirmationDispatchedAt = null,
                        outcomeVerifiedAt = null,
                        dispatchCount = dispatchCount,
                        timelineEvents = timeline,
                        reason = "Failed to open Shipt offer card"
                    )
                }

                // Wait for order detail screen containing "Claim Order" to appear
                workingSnapshot = bridge.readCurrentSnapshot()
                acceptControl = adapter.findAcceptControl(workingSnapshot)
                if (acceptControl == null && transitionPollIntervalMs > 0L && confirmDialogWaitMs > 0L) {
                    var waited = 0L
                    while (acceptControl == null && waited < confirmDialogWaitMs) {
                        delay(transitionPollIntervalMs)
                        waited += transitionPollIntervalMs
                        workingSnapshot = bridge.readCurrentSnapshot()
                        acceptControl = adapter.findAcceptControl(workingSnapshot)
                    }
                }
            }
        }

        if (acceptControl == null) {
            timeline += "CONTROL_MISSING" to "Accept/Claim control missing or disabled"
            return AutomationExecutionResult(
                finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                resultingOfferStatus = OfferStatus.NEEDS_REVIEW,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = null,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = dispatchCount,
                timelineEvents = timeline,
                reason = "Accept accessibility control not found"
            )
        }

        // Hide floating overlay before dispatching tap so it can never intercept touches
        if (!overlayHidden) {
            onBeforeTapDispatch?.invoke()
        }

        val tapAt = clock()
        val dispatched = bridge.dispatchTap(acceptControl)
        dispatchCount += 1
        timeline += "TAP" to "Dispatched Accept tap once ('${acceptControl.label}', id=${acceptControl.controlId}, ${acceptControl.boundsWidth}x${acceptControl.boundsHeight}, success=$dispatched)"
        if (!dispatched) {
            return AutomationExecutionResult(
                finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = tapAt,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = dispatchCount,
                timelineEvents = timeline,
                reason = "Accept tap dispatch failed — no retry attempted"
            )
        }

        // Multi-step accept Step 3 (Shipt): wait for Claim Confirmation dialog and tap Confirm once
        var confirmDispatchedAt: Long? = null
        if (adapter.expectsMultiStepAccept) {
            var confirmSnap = bridge.readCurrentSnapshot()
            if (!adapter.isAcceptConfirmationDialog(confirmSnap) &&
                !isReliableAcceptTransition(confirmSnap, adapter) &&
                transitionPollIntervalMs > 0L && confirmDialogWaitMs > 0L
            ) {
                var waited = 0L
                while (waited < confirmDialogWaitMs) {
                    delay(transitionPollIntervalMs)
                    waited += transitionPollIntervalMs
                    confirmSnap = bridge.readCurrentSnapshot()
                    if (adapter.isAcceptConfirmationDialog(confirmSnap) ||
                        isReliableAcceptTransition(confirmSnap, adapter)
                    ) {
                        break
                    }
                }
            }

            if (adapter.isAcceptConfirmationDialog(confirmSnap)) {
                val confirmControl = adapter.findAcceptConfirmControl(confirmSnap)
                if (confirmControl == null) {
                    timeline += "ACCEPT_CONFIRM_MISSING" to "Claim confirmation control not found"
                    return AutomationExecutionResult(
                        finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                        resultingOfferStatus = OfferStatus.NEEDS_REVIEW,
                        decisionRequestedAt = requestedAt,
                        nativeTapDispatchedAt = tapAt,
                        confirmationDispatchedAt = null,
                        outcomeVerifiedAt = null,
                        dispatchCount = dispatchCount,
                        timelineEvents = timeline,
                        reason = "Claim confirmation button missing"
                    )
                }
                confirmDispatchedAt = clock()
                val confirmOk = bridge.dispatchTap(confirmControl)
                dispatchCount += 1
                timeline += "ACCEPT_CONFIRM" to "Dispatched Claim confirmation once ('${confirmControl.label}', id=${confirmControl.controlId}, success=$confirmOk)"
                if (!confirmOk) {
                    return AutomationExecutionResult(
                        finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                        resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
                        decisionRequestedAt = requestedAt,
                        nativeTapDispatchedAt = tapAt,
                        confirmationDispatchedAt = confirmDispatchedAt,
                        outcomeVerifiedAt = null,
                        dispatchCount = dispatchCount,
                        timelineEvents = timeline,
                        reason = "Claim confirmation tap dispatch failed"
                    )
                }
            }
        }

        if (!requireVerification) {
            val verifiedAt = clock()
            timeline += "ACCEPTED" to "Acceptance recorded (verification disabled)"
            return AutomationExecutionResult(
                finalState = AutomationState.VERIFIED_ACCEPTED,
                resultingOfferStatus = OfferStatus.ACCEPTED,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = tapAt,
                confirmationDispatchedAt = confirmDispatchedAt,
                outcomeVerifiedAt = verifiedAt,
                dispatchCount = dispatchCount,
                timelineEvents = timeline,
                reason = "Accepted"
            )
        }

        // Poll briefly for platform transition into pickup/navigation screen (instant exit when already transitioned)
        var postSnapshot = bridge.readCurrentSnapshot()
        var isReliable = isReliableAcceptTransition(postSnapshot, adapter)
        if (!isReliable && transitionPollIntervalMs > 0L && acceptTransitionWaitMs > 0L) {
            var waited = 0L
            while (!isReliable && waited < acceptTransitionWaitMs) {
                delay(transitionPollIntervalMs)
                waited += transitionPollIntervalMs
                postSnapshot = bridge.readCurrentSnapshot()
                isReliable = isReliableAcceptTransition(postSnapshot, adapter)
            }
        }

        return if (isReliable) {
            val verifiedAt = clock()
            timeline += "ACCEPTED" to "Verified transition into pickup/delivery workflow"
            AutomationExecutionResult(
                finalState = AutomationState.VERIFIED_ACCEPTED,
                resultingOfferStatus = OfferStatus.ACCEPTED,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = tapAt,
                confirmationDispatchedAt = confirmDispatchedAt,
                outcomeVerifiedAt = verifiedAt,
                dispatchCount = dispatchCount,
                timelineEvents = timeline,
                reason = "Verified transition to active pickup screen"
            )
        } else {
            timeline += "VERIFY_FAILED" to "Post-accept transition not positively verified"
            AutomationExecutionResult(
                finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = tapAt,
                confirmationDispatchedAt = confirmDispatchedAt,
                outcomeVerifiedAt = null,
                dispatchCount = dispatchCount,
                timelineEvents = timeline,
                reason = "Could not verify transition into pickup screen"
            )
        }
    }

    private fun isReliableAcceptTransition(
        snapshot: CapturedScreenSnapshot,
        adapter: PlatformAdapter
    ): Boolean {
        return snapshot.isReadableForeground &&
            !snapshot.isBlankOrError &&
            adapter.matchesPackage(snapshot.packageName) &&
            adapter.isAcceptedPickupTransition(snapshot)
    }

    private suspend fun runAutoDecline(
        preTapSnapshot: CapturedScreenSnapshot,
        expectedFingerprint: String,
        adapter: PlatformAdapter,
        bridge: PlatformActionBridge,
        requestedAt: Long,
        requireDeclineConfirmation: Boolean,
        onBeforeTapDispatch: (suspend () -> Unit)?,
        extractFingerprint: (CapturedScreenSnapshot) -> String?,
        timeline: MutableList<Pair<String, String>>
    ): AutomationExecutionResult {
        val declineControl = adapter.findDeclineControl(preTapSnapshot)
            ?: run {
                timeline += "CONTROL_MISSING" to "Decline control missing or disabled"
                return AutomationExecutionResult(
                    finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                    resultingOfferStatus = OfferStatus.NEEDS_REVIEW,
                    decisionRequestedAt = requestedAt,
                    nativeTapDispatchedAt = null,
                    confirmationDispatchedAt = null,
                    outcomeVerifiedAt = null,
                    dispatchCount = 0,
                    timelineEvents = timeline,
                    reason = "Decline accessibility control not found"
                )
            }

        // Hide floating overlay before tapping so top-right Decline / X buttons are unobstructed
        onBeforeTapDispatch?.invoke()

        val tapAt = clock()
        val dispatched = bridge.dispatchTap(declineControl)
        var dispatchCount = 1
        timeline += "TAP" to "Dispatched Decline tap once ('${declineControl.label}', id=${declineControl.controlId}, ${declineControl.boundsWidth}x${declineControl.boundsHeight}, success=$dispatched)"
        if (!dispatched) {
            return AutomationExecutionResult(
                finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = tapAt,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = dispatchCount,
                timelineEvents = timeline,
                reason = "Decline tap dispatch failed"
            )
        }

        // Step 2 (DoorDash 2-step decline): wait for confirmation modal to animate in OR verified offer exit.
        // CRITICAL: On platforms with 2-step decline (DoorDash), tapping Decline briefly dismisses the offer card
        // into an intermediate map/transition frame BEFORE "Are you sure you want to decline this offer?" animates in.
        // Never short-circuit the confirmation wait on a single transient frame!
        var confirmDispatchedAt: Long? = null
        var afterDeclineSnapshot = bridge.readCurrentSnapshot()
        var settledTwoStepWithoutModal = false

        val waitForTwoStepModal = adapter.expectsTwoStepDecline && requireDeclineConfirmation
        if (!adapter.isDeclineConfirmationDialog(afterDeclineSnapshot) &&
            transitionPollIntervalMs > 0L && confirmDialogWaitMs > 0L
        ) {
            if (waitForTwoStepModal) {
                var waited = 0L
                val minSettleForExitWithoutModal = minOf(confirmDialogWaitMs, 1_000L)
                var consecutiveExitFrames = 0
                while (waited < confirmDialogWaitMs) {
                    delay(transitionPollIntervalMs)
                    waited += transitionPollIntervalMs
                    afterDeclineSnapshot = bridge.readCurrentSnapshot()
                    if (adapter.isDeclineConfirmationDialog(afterDeclineSnapshot)) {
                        break
                    }
                    if (isVerifiedOfferExit(afterDeclineSnapshot, expectedFingerprint, adapter, extractFingerprint)) {
                        consecutiveExitFrames++
                        if (waited >= minSettleForExitWithoutModal && consecutiveExitFrames >= 2) {
                            settledTwoStepWithoutModal = true
                            break
                        }
                    } else {
                        consecutiveExitFrames = 0
                    }
                }
            } else if (!isVerifiedOfferExit(afterDeclineSnapshot, expectedFingerprint, adapter, extractFingerprint)) {
                var waited = 0L
                while (waited < confirmDialogWaitMs) {
                    delay(transitionPollIntervalMs)
                    waited += transitionPollIntervalMs
                    afterDeclineSnapshot = bridge.readCurrentSnapshot()
                    if (adapter.isDeclineConfirmationDialog(afterDeclineSnapshot) ||
                        isVerifiedOfferExit(afterDeclineSnapshot, expectedFingerprint, adapter, extractFingerprint)
                    ) {
                        break
                    }
                }
            }
        }

        // Strict single-dispatch helper for the 2nd-step confirmation dialog (can fire at most once).
        suspend fun dispatchDeclineConfirmationOnce(
            confirmSnapshot: CapturedScreenSnapshot
        ): AutomationExecutionResult? {
            if (confirmDispatchedAt != null) return null
            if (!requireDeclineConfirmation) {
                timeline += "CONFIRM_HELD" to "Decline confirmation dialog present but auto-confirm is off"
                return AutomationExecutionResult(
                    finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                    resultingOfferStatus = OfferStatus.NEEDS_REVIEW,
                    decisionRequestedAt = requestedAt,
                    nativeTapDispatchedAt = tapAt,
                    confirmationDispatchedAt = null,
                    outcomeVerifiedAt = null,
                    dispatchCount = dispatchCount,
                    timelineEvents = timeline,
                    reason = "Awaiting manual confirmation on decline dialog"
                )
            }
            val confirmControl = adapter.findDeclineConfirmControl(confirmSnapshot)
            if (confirmControl == null) {
                timeline += "CONFIRM_CONTROL_MISSING" to "Confirmation control not found"
                return AutomationExecutionResult(
                    finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                    resultingOfferStatus = OfferStatus.NEEDS_REVIEW,
                    decisionRequestedAt = requestedAt,
                    nativeTapDispatchedAt = tapAt,
                    confirmationDispatchedAt = null,
                    outcomeVerifiedAt = null,
                    dispatchCount = dispatchCount,
                    timelineEvents = timeline,
                    reason = "Decline confirmation button missing"
                )
            }
            confirmDispatchedAt = clock()
            val confirmOk = bridge.dispatchTap(confirmControl)
            dispatchCount += 1
            timeline += "DECLINE_CONFIRM" to "Dispatched decline confirmation once ('${confirmControl.label}', id=${confirmControl.controlId}, ${confirmControl.boundsWidth}x${confirmControl.boundsHeight}, success=$confirmOk)"
            if (!confirmOk) {
                return AutomationExecutionResult(
                    finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                    resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
                    decisionRequestedAt = requestedAt,
                    nativeTapDispatchedAt = tapAt,
                    confirmationDispatchedAt = confirmDispatchedAt,
                    outcomeVerifiedAt = null,
                    dispatchCount = dispatchCount,
                    timelineEvents = timeline,
                    reason = "Confirmation tap dispatch failed"
                )
            }
            return null
        }

        var usedPreCheckAsCheck1 = false
        if (adapter.isDeclineConfirmationDialog(afterDeclineSnapshot)) {
            dispatchDeclineConfirmationOnce(afterDeclineSnapshot)?.let { return it }
        } else {
            usedPreCheckAsCheck1 = (!waitForTwoStepModal || settledTwoStepWithoutModal) &&
                isVerifiedOfferExit(afterDeclineSnapshot, expectedFingerprint, adapter, extractFingerprint)
        }

        // Two fresh readable foreground checks separated by ~1.5-2.5s to verify confirmed offer exit.
        // If DoorDash's confirmation sheet animates in late during Check 1 or Check 2 (and confirm hasn't been
        // dispatched yet), dispatch the single confirmation tap once and restart the dual post-confirm check.
        var verificationPass = 0
        while (verificationPass < 2) {
            var check1 = if (verificationPass == 0 && usedPreCheckAsCheck1) {
                afterDeclineSnapshot
            } else {
                bridge.readCurrentSnapshot()
            }

            if (confirmDispatchedAt == null && adapter.isDeclineConfirmationDialog(check1)) {
                dispatchDeclineConfirmationOnce(check1)?.let { return it }
                usedPreCheckAsCheck1 = false
                verificationPass++
                continue
            }

            var check1Valid = isVerifiedOfferExit(check1, expectedFingerprint, adapter, extractFingerprint)
            var lateConfirmHandled = false
            if (!check1Valid && transitionPollIntervalMs > 0L && confirmDialogWaitMs > 0L) {
                var waited = 0L
                val maxSettle = 1_500L
                while (!check1Valid && waited < maxSettle) {
                    delay(transitionPollIntervalMs)
                    waited += transitionPollIntervalMs
                    check1 = bridge.readCurrentSnapshot()
                    if (confirmDispatchedAt == null && adapter.isDeclineConfirmationDialog(check1)) {
                        dispatchDeclineConfirmationOnce(check1)?.let { return it }
                        usedPreCheckAsCheck1 = false
                        lateConfirmHandled = true
                        break
                    }
                    check1Valid = isVerifiedOfferExit(check1, expectedFingerprint, adapter, extractFingerprint)
                }
            }
            if (lateConfirmHandled) {
                verificationPass++
                continue
            }
            if (!check1Valid) {
                timeline += "VERIFY_CHECK_1_FAILED" to "First post-decline foreground check did not verify exit"
                return AutomationExecutionResult(
                    finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                    resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
                    decisionRequestedAt = requestedAt,
                    nativeTapDispatchedAt = tapAt,
                    confirmationDispatchedAt = confirmDispatchedAt,
                    outcomeVerifiedAt = null,
                    dispatchCount = dispatchCount,
                    timelineEvents = timeline,
                    reason = "Offer exit not reliably verified on first foreground check"
                )
            }

            if (declineVerificationIntervalMs > 0) {
                delay(declineVerificationIntervalMs)
            }

            var check2 = bridge.readCurrentSnapshot()
            if (confirmDispatchedAt == null && adapter.isDeclineConfirmationDialog(check2)) {
                dispatchDeclineConfirmationOnce(check2)?.let { return it }
                usedPreCheckAsCheck1 = false
                verificationPass++
                continue
            }

            var check2Valid = isVerifiedOfferExit(check2, expectedFingerprint, adapter, extractFingerprint)
            // If check2 caught a brief transient blank/loading transition inside the same platform,
            // allow a short bounded settle poll while still strictly requiring a readable non-offer screen.
            if (!check2Valid &&
                transitionPollIntervalMs > 0L &&
                confirmDialogWaitMs > 0L &&
                (!check2.isReadableForeground || check2.isBlankOrError)
            ) {
                var waited2 = 0L
                val maxSettle2 = 800L
                while (!check2Valid && waited2 < maxSettle2) {
                    delay(transitionPollIntervalMs)
                    waited2 += transitionPollIntervalMs
                    check2 = bridge.readCurrentSnapshot()
                    if (confirmDispatchedAt == null && adapter.isDeclineConfirmationDialog(check2)) {
                        dispatchDeclineConfirmationOnce(check2)?.let { return it }
                        usedPreCheckAsCheck1 = false
                        lateConfirmHandled = true
                        break
                    }
                    check2Valid = isVerifiedOfferExit(check2, expectedFingerprint, adapter, extractFingerprint)
                }
                if (lateConfirmHandled) {
                    verificationPass++
                    continue
                }
            }
            if (!check2Valid) {
                timeline += "VERIFY_CHECK_2_FAILED" to "Second post-decline foreground check failed verification"
                return AutomationExecutionResult(
                    finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                    resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
                    decisionRequestedAt = requestedAt,
                    nativeTapDispatchedAt = tapAt,
                    confirmationDispatchedAt = confirmDispatchedAt,
                    outcomeVerifiedAt = null,
                    dispatchCount = dispatchCount,
                    timelineEvents = timeline,
                    reason = "Offer exit not reliably verified on second foreground check"
                )
            }

            val verifiedAt = clock()
            timeline += "DECLINED" to "Confirmed offer exit across two readable foreground checks"
            return AutomationExecutionResult(
                finalState = AutomationState.VERIFIED_DECLINED,
                resultingOfferStatus = OfferStatus.DECLINED,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = tapAt,
                confirmationDispatchedAt = confirmDispatchedAt,
                outcomeVerifiedAt = verifiedAt,
                dispatchCount = dispatchCount,
                timelineEvents = timeline,
                reason = "Verified decline after dual foreground checks"
            )
        }

        timeline += "VERIFY_CHECK_2_FAILED" to "Post-confirmation exit verification exhausted"
        return AutomationExecutionResult(
            finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
            resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
            decisionRequestedAt = requestedAt,
            nativeTapDispatchedAt = tapAt,
            confirmationDispatchedAt = confirmDispatchedAt,
            outcomeVerifiedAt = null,
            dispatchCount = dispatchCount,
            timelineEvents = timeline,
            reason = "Offer exit not reliably verified after confirmation"
        )
    }

    private fun isVerifiedOfferExit(
        snapshot: CapturedScreenSnapshot,
        declinedFingerprint: String,
        adapter: PlatformAdapter,
        extractFingerprint: (CapturedScreenSnapshot) -> String?
    ): Boolean {
        // Reject blank screens, unreadable foreground, errors, or unrelated apps as proof
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        if (!adapter.matchesPackage(snapshot.packageName)) return false
        if (adapter.isDeclineConfirmationDialog(snapshot)) return false
        // Must not still be showing the same offer
        if (adapter.isOfferScreen(snapshot)) {
            val fp = extractFingerprint(snapshot)
            if (fp == declinedFingerprint) return false
        }
        return true
    }
}
