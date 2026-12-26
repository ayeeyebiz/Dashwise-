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
 * In Creator-Program compliant mode, this operates on DashWise's simulated/in-app sandbox
 * without requiring BIND_ACCESSIBILITY_SERVICE.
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
 * - Uses two fresh readable foreground checks (1.5-2.5s apart) to verify decline exit
 * - Never treats blank screens, lost foreground, errors, or unrelated transitions as proof
 */
class AutomationStateMachine(
    private val cancellationIntervalMs: Long = 800L,
    private val declineVerificationIntervalMs: Long = 1_800L,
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
        extractFingerprint: (CapturedScreenSnapshot) -> String?
    ): AutomationExecutionResult {
        val timeline = mutableListOf<Pair<String, String>>()
        val requestedAt = clock()
        cancelledOfferId = null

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
        val preTapSnapshot = bridge.readCurrentSnapshot()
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

        val currentFingerprint = extractFingerprint(preTapSnapshot)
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
                timeline = timeline
            )
            AutomationDecisionAction.AUTO_DECLINE -> runAutoDecline(
                preTapSnapshot = preTapSnapshot,
                expectedFingerprint = expectedFingerprint,
                adapter = adapter,
                bridge = bridge,
                requestedAt = requestedAt,
                requireDeclineConfirmation = requireDeclineConfirmation,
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
        timeline: MutableList<Pair<String, String>>
    ): AutomationExecutionResult {
        val acceptControl = preTapSnapshot.findControl("accept", "claim")
            ?: run {
                timeline += "CONTROL_MISSING" to "Accept control missing or disabled"
                return AutomationExecutionResult(
                    finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                    resultingOfferStatus = OfferStatus.NEEDS_REVIEW,
                    decisionRequestedAt = requestedAt,
                    nativeTapDispatchedAt = null,
                    confirmationDispatchedAt = null,
                    outcomeVerifiedAt = null,
                    dispatchCount = 0,
                    timelineEvents = timeline,
                    reason = "Accept accessibility control not found"
                )
            }

        val tapAt = clock()
        val dispatched = bridge.dispatchTap(acceptControl)
        timeline += "TAP" to "Dispatched Accept tap once (success=$dispatched)"
        if (!dispatched) {
            return AutomationExecutionResult(
                finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = tapAt,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = 1,
                timelineEvents = timeline,
                reason = "Accept tap dispatch failed — no retry attempted"
            )
        }

        if (!requireVerification) {
            val verifiedAt = clock()
            timeline += "ACCEPTED" to "Acceptance recorded (verification disabled)"
            return AutomationExecutionResult(
                finalState = AutomationState.VERIFIED_ACCEPTED,
                resultingOfferStatus = OfferStatus.ACCEPTED,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = tapAt,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = verifiedAt,
                dispatchCount = 1,
                timelineEvents = timeline,
                reason = "Accepted"
            )
        }

        val postSnapshot = bridge.readCurrentSnapshot()
        val isReliable = postSnapshot.isReadableForeground &&
            !postSnapshot.isBlankOrError &&
            adapter.matchesPackage(postSnapshot.packageName) &&
            adapter.isAcceptedPickupTransition(postSnapshot)

        return if (isReliable) {
            val verifiedAt = clock()
            timeline += "ACCEPTED" to "Verified transition into pickup/delivery workflow"
            AutomationExecutionResult(
                finalState = AutomationState.VERIFIED_ACCEPTED,
                resultingOfferStatus = OfferStatus.ACCEPTED,
                decisionRequestedAt = requestedAt,
                nativeTapDispatchedAt = tapAt,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = verifiedAt,
                dispatchCount = 1,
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
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = 1,
                timelineEvents = timeline,
                reason = "Could not verify transition into pickup screen"
            )
        }
    }

    private suspend fun runAutoDecline(
        preTapSnapshot: CapturedScreenSnapshot,
        expectedFingerprint: String,
        adapter: PlatformAdapter,
        bridge: PlatformActionBridge,
        requestedAt: Long,
        requireDeclineConfirmation: Boolean,
        extractFingerprint: (CapturedScreenSnapshot) -> String?,
        timeline: MutableList<Pair<String, String>>
    ): AutomationExecutionResult {
        val declineControl = preTapSnapshot.findControl("decline", "dismiss", "reject")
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

        val tapAt = clock()
        val dispatched = bridge.dispatchTap(declineControl)
        var dispatchCount = 1
        timeline += "TAP" to "Dispatched Decline tap once (success=$dispatched)"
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

        // Check for decline confirmation dialog
        var confirmDispatchedAt: Long? = null
        val afterDeclineSnapshot = bridge.readCurrentSnapshot()
        if (adapter.isDeclineConfirmationDialog(afterDeclineSnapshot)) {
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
            val confirmControl = afterDeclineSnapshot.findControl("confirm", "decline order", "decline", "yes")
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
            timeline += "DECLINE_CONFIRM" to "Dispatched decline confirmation once (success=$confirmOk)"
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
        }

        // Two fresh readable foreground checks separated by ~1.5-2.5s to verify confirmed offer exit
        val check1 = bridge.readCurrentSnapshot()
        val check1Valid = isVerifiedOfferExit(check1, expectedFingerprint, adapter, extractFingerprint)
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

        val check2 = bridge.readCurrentSnapshot()
        val check2Valid = isVerifiedOfferExit(check2, expectedFingerprint, adapter, extractFingerprint)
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
