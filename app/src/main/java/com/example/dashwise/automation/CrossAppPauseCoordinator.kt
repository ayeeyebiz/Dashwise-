package com.example.dashwise.automation

import com.example.dashwise.capture.CapturedControlNode
import com.example.dashwise.capture.CapturedScreenSnapshot
import com.example.dashwise.model.DeliveryPlatform
import kotlinx.coroutines.delay
import java.util.Locale

enum class CrossAppPauseOutcome {
    PAUSED_VERIFIED,
    RESUMED_VERIFIED,
    ALREADY_PAUSED,
    ALREADY_ONLINE,
    NOT_ONLINE,
    NOT_INSTALLED,
    SKIPPED_ACTIVE_ORDER,
    FAILED_CONTROL_NOT_FOUND,
    FAILED_UNVERIFIED
}

data class CrossAppPauseResult(
    val targetPlatform: DeliveryPlatform,
    val outcome: CrossAppPauseOutcome,
    val message: String,
    val tapsDispatched: Int = 0
) {
    val isSuccess: Boolean
        get() = outcome in setOf(
            CrossAppPauseOutcome.PAUSED_VERIFIED,
            CrossAppPauseOutcome.RESUMED_VERIFIED,
            CrossAppPauseOutcome.ALREADY_PAUSED,
            CrossAppPauseOutcome.ALREADY_ONLINE
        )
}

interface CrossAppSwitchBridge {
    fun isPlatformAppInstalled(platform: DeliveryPlatform): Boolean
    suspend fun launchPlatformApp(platform: DeliveryPlatform): Boolean
    suspend fun readPlatformSnapshot(platform: DeliveryPlatform): CapturedScreenSnapshot
    suspend fun dispatchTap(control: CapturedControlNode): Boolean
    suspend fun swipeUpBottomSheet(): Boolean
}

/**
 * Safely switches to the companion delivery platform to pause DoorDash Dasher while on an Uber
 * delivery, or stop new Uber Driver requests while on a DoorDash delivery, then immediately returns
 * the driver to their active delivery app.
 *
 * Safety invariants:
 * - NEVER taps "End Dash", "Cancel", "Unassign", "Sign out", or "Delete".
 * - NEVER pauses DoorDash if DoorDash already has an active delivery in progress.
 * - Always switches back to [returnToPlatform] in a finally block so the driver is never stranded.
 */
class CrossAppPauseCoordinator(
    private val appSwitchWaitMs: Long = 850L,
    private val uiStepWaitMs: Long = 600L,
    private val verifyPollAttempts: Int = 4,
    private val verifyPollIntervalMs: Long = 450L
) {
    companion object {
        private val DOORDASH_FORBIDDEN_KEYWORDS = listOf(
            "end dash",
            "end your dash",
            "end_dash",
            "quit",
            "sign out",
            "log out",
            "cancel",
            "unassign",
            "delete",
            "resume"
        )
        private val UBER_FORBIDDEN_KEYWORDS = listOf(
            "cancel",
            "unassign",
            "sign out",
            "log out",
            "delete",
            "decline",
            "reject",
            "end trip",
            "report"
        )
    }

    suspend fun pauseDoorDash(
        bridge: CrossAppSwitchBridge,
        returnToPlatform: DeliveryPlatform? = DeliveryPlatform.UBER_EATS
    ): CrossAppPauseResult {
        if (!bridge.isPlatformAppInstalled(DeliveryPlatform.DOORDASH)) {
            return CrossAppPauseResult(
                targetPlatform = DeliveryPlatform.DOORDASH,
                outcome = CrossAppPauseOutcome.NOT_INSTALLED,
                message = "DoorDash Dasher is not installed"
            )
        }

        var taps = 0
        try {
            if (!bridge.launchPlatformApp(DeliveryPlatform.DOORDASH)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.DOORDASH,
                    outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                    message = "Could not open DoorDash Dasher"
                )
            }

            var snap = waitForPlatformSnapshot(bridge, DeliveryPlatform.DOORDASH)
            if (isDoorDashPaused(snap)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.DOORDASH,
                    outcome = CrossAppPauseOutcome.ALREADY_PAUSED,
                    message = "DoorDash is already paused"
                )
            }
            if (isDoorDashNotDashing(snap)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.DOORDASH,
                    outcome = CrossAppPauseOutcome.NOT_ONLINE,
                    message = "DoorDash is not currently dashing"
                )
            }
            if (isDoorDashOnActiveOrder(snap)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.DOORDASH,
                    outcome = CrossAppPauseOutcome.SKIPPED_ACTIVE_ORDER,
                    message = "Skipped pausing DoorDash because a DoorDash delivery is already active"
                )
            }

            // Step 1: Look for a direct "Pause orders" / "Pause dash" button
            var pauseControl = findDoorDashPauseControl(snap)
            if (pauseControl == null) {
                // Step 2: Open DoorDash side menu / dash options drawer
                val menuControl = findDoorDashMenuControl(snap)
                if (menuControl != null) {
                    if (bridge.dispatchTap(menuControl)) {
                        taps++
                        delay(uiStepWaitMs)
                        snap = bridge.readPlatformSnapshot(DeliveryPlatform.DOORDASH)
                        if (isDoorDashPaused(snap)) {
                            return CrossAppPauseResult(
                                targetPlatform = DeliveryPlatform.DOORDASH,
                                outcome = CrossAppPauseOutcome.PAUSED_VERIFIED,
                                message = "Paused DoorDash",
                                tapsDispatched = taps
                            )
                        }
                        pauseControl = findDoorDashPauseControl(snap)
                    }
                }
            }

            if (pauseControl == null) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.DOORDASH,
                    outcome = CrossAppPauseOutcome.FAILED_CONTROL_NOT_FOUND,
                    message = "Could not find Pause orders button in DoorDash",
                    tapsDispatched = taps
                )
            }

            if (!bridge.dispatchTap(pauseControl)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.DOORDASH,
                    outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                    message = "Failed to tap Pause orders in DoorDash",
                    tapsDispatched = taps
                )
            }
            taps++

            // Step 3: Verify paused state (handling an optional confirmation button without ever touching End Dash)
            repeat(verifyPollAttempts) {
                delay(verifyPollIntervalMs)
                val after = bridge.readPlatformSnapshot(DeliveryPlatform.DOORDASH)
                if (isDoorDashPaused(after)) {
                    val activeLabel = when (returnToPlatform) {
                        DeliveryPlatform.SHIPT -> "Shipt order"
                        DeliveryPlatform.UBER_EATS -> "Uber delivery"
                        else -> "active delivery"
                    }
                    return CrossAppPauseResult(
                        targetPlatform = DeliveryPlatform.DOORDASH,
                        outcome = CrossAppPauseOutcome.PAUSED_VERIFIED,
                        message = "DoorDash paused while on $activeLabel",
                        tapsDispatched = taps
                    )
                }
                val confirmPause = findDoorDashConfirmPauseControl(after)
                if (confirmPause != null && confirmPause != pauseControl) {
                    if (bridge.dispatchTap(confirmPause)) {
                        taps++
                    }
                }
            }

            return CrossAppPauseResult(
                targetPlatform = DeliveryPlatform.DOORDASH,
                outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                message = "Tapped Pause in DoorDash but could not confirm paused state",
                tapsDispatched = taps
            )
        } finally {
            if (returnToPlatform != null) {
                delay(250L)
                bridge.launchPlatformApp(returnToPlatform)
            }
        }
    }

    suspend fun stopUberRequests(
        bridge: CrossAppSwitchBridge,
        returnToPlatform: DeliveryPlatform? = DeliveryPlatform.DOORDASH
    ): CrossAppPauseResult {
        if (!bridge.isPlatformAppInstalled(DeliveryPlatform.UBER_EATS)) {
            return CrossAppPauseResult(
                targetPlatform = DeliveryPlatform.UBER_EATS,
                outcome = CrossAppPauseOutcome.NOT_INSTALLED,
                message = "Uber Driver is not installed"
            )
        }

        var taps = 0
        try {
            if (!bridge.launchPlatformApp(DeliveryPlatform.UBER_EATS)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.UBER_EATS,
                    outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                    message = "Could not open Uber Driver"
                )
            }

            var snap = waitForPlatformSnapshot(bridge, DeliveryPlatform.UBER_EATS)
            if (isUberStoppedOrOffline(snap)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.UBER_EATS,
                    outcome = CrossAppPauseOutcome.ALREADY_PAUSED,
                    message = "Uber Driver requests are already stopped"
                )
            }

            val uberHasActiveTrip = isUberOnActiveOrder(snap)

            // Step 1: Check for direct Coffee Cup / Stop new requests / Go offline button
            var stopControl = findUberStopRequestsControl(snap, allowGoOffline = !uberHasActiveTrip)
            if (stopControl == null) {
                // Step 2: Open Uber Driver bottom drawer / Trip Planner menu
                val drawerBtn = findUberDrawerOrMenuControl(snap)
                val opened = if (drawerBtn != null) {
                    val ok = bridge.dispatchTap(drawerBtn)
                    if (ok) taps++
                    ok
                } else {
                    bridge.swipeUpBottomSheet()
                }
                if (opened) {
                    delay(uiStepWaitMs)
                    snap = bridge.readPlatformSnapshot(DeliveryPlatform.UBER_EATS)
                    if (isUberStoppedOrOffline(snap)) {
                        return CrossAppPauseResult(
                            targetPlatform = DeliveryPlatform.UBER_EATS,
                            outcome = CrossAppPauseOutcome.PAUSED_VERIFIED,
                            message = "Stopped Uber Driver requests",
                            tapsDispatched = taps
                        )
                    }
                    stopControl = findUberStopRequestsControl(snap, allowGoOffline = !isUberOnActiveOrder(snap))
                }
            }

            if (stopControl == null) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.UBER_EATS,
                    outcome = CrossAppPauseOutcome.FAILED_CONTROL_NOT_FOUND,
                    message = "Could not find Stop new requests or Go offline control in Uber Driver",
                    tapsDispatched = taps
                )
            }

            if (!bridge.dispatchTap(stopControl)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.UBER_EATS,
                    outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                    message = "Failed to tap Stop requests in Uber Driver",
                    tapsDispatched = taps
                )
            }
            taps++

            // Step 3: Verify Uber transitioned to requests-paused or offline
            repeat(verifyPollAttempts) {
                delay(verifyPollIntervalMs)
                val after = bridge.readPlatformSnapshot(DeliveryPlatform.UBER_EATS)
                if (isUberStoppedOrOffline(after)) {
                    val activeLabel = when (returnToPlatform) {
                        DeliveryPlatform.SHIPT -> "Shipt"
                        DeliveryPlatform.DOORDASH -> "DoorDash"
                        else -> "active delivery"
                    }
                    return CrossAppPauseResult(
                        targetPlatform = DeliveryPlatform.UBER_EATS,
                        outcome = CrossAppPauseOutcome.PAUSED_VERIFIED,
                        message = "Stopped new Uber Driver requests while on $activeLabel",
                        tapsDispatched = taps
                    )
                }
            }

            return CrossAppPauseResult(
                targetPlatform = DeliveryPlatform.UBER_EATS,
                outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                message = "Tapped Stop requests in Uber Driver but could not confirm paused state",
                tapsDispatched = taps
            )
        } finally {
            if (returnToPlatform != null) {
                delay(250L)
                bridge.launchPlatformApp(returnToPlatform)
            }
        }
    }

    suspend fun resumeDoorDash(
        bridge: CrossAppSwitchBridge,
        returnToPlatform: DeliveryPlatform? = null
    ): CrossAppPauseResult {
        if (!bridge.isPlatformAppInstalled(DeliveryPlatform.DOORDASH)) {
            return CrossAppPauseResult(
                targetPlatform = DeliveryPlatform.DOORDASH,
                outcome = CrossAppPauseOutcome.NOT_INSTALLED,
                message = "DoorDash Dasher is not installed"
            )
        }
        var taps = 0
        try {
            if (!bridge.launchPlatformApp(DeliveryPlatform.DOORDASH)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.DOORDASH,
                    outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                    message = "Could not open DoorDash Dasher"
                )
            }
            val snap = waitForPlatformSnapshot(bridge, DeliveryPlatform.DOORDASH)
            if (!isDoorDashPaused(snap)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.DOORDASH,
                    outcome = CrossAppPauseOutcome.ALREADY_ONLINE,
                    message = "DoorDash is already active"
                )
            }
            val resumeBtn = snap.findControlExcluding(
                keywords = listOf("resume dash", "resume dashing", "resume orders", "resume"),
                excludeKeywords = listOf("end dash", "end your dash", "cancel", "sign out")
            ) ?: return CrossAppPauseResult(
                targetPlatform = DeliveryPlatform.DOORDASH,
                outcome = CrossAppPauseOutcome.FAILED_CONTROL_NOT_FOUND,
                message = "Could not find Resume Dash button"
            )
            if (!bridge.dispatchTap(resumeBtn)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.DOORDASH,
                    outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                    message = "Failed to tap Resume Dash"
                )
            }
            taps++
            repeat(verifyPollAttempts) {
                delay(verifyPollIntervalMs)
                val after = bridge.readPlatformSnapshot(DeliveryPlatform.DOORDASH)
                if (!isDoorDashPaused(after) && after.isReadableForeground && !after.isBlankOrError) {
                    return CrossAppPauseResult(
                        targetPlatform = DeliveryPlatform.DOORDASH,
                        outcome = CrossAppPauseOutcome.RESUMED_VERIFIED,
                        message = "Resumed DoorDash",
                        tapsDispatched = taps
                    )
                }
            }
            return CrossAppPauseResult(
                targetPlatform = DeliveryPlatform.DOORDASH,
                outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                message = "Could not confirm DoorDash resumed",
                tapsDispatched = taps
            )
        } finally {
            if (returnToPlatform != null) {
                delay(250L)
                bridge.launchPlatformApp(returnToPlatform)
            }
        }
    }

    suspend fun resumeUberRequests(
        bridge: CrossAppSwitchBridge,
        returnToPlatform: DeliveryPlatform? = null
    ): CrossAppPauseResult {
        if (!bridge.isPlatformAppInstalled(DeliveryPlatform.UBER_EATS)) {
            return CrossAppPauseResult(
                targetPlatform = DeliveryPlatform.UBER_EATS,
                outcome = CrossAppPauseOutcome.NOT_INSTALLED,
                message = "Uber Driver is not installed"
            )
        }
        var taps = 0
        try {
            if (!bridge.launchPlatformApp(DeliveryPlatform.UBER_EATS)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.UBER_EATS,
                    outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                    message = "Could not open Uber Driver"
                )
            }
            val snap = waitForPlatformSnapshot(bridge, DeliveryPlatform.UBER_EATS)
            if (!isUberStoppedOrOffline(snap)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.UBER_EATS,
                    outcome = CrossAppPauseOutcome.ALREADY_ONLINE,
                    message = "Uber Driver is already online"
                )
            }
            val resumeBtn = snap.findControlExcluding(
                keywords = listOf("resume requests", "resume", "go online", "go"),
                excludeKeywords = listOf("go offline", "offline", "stop", "cancel", "sign out")
            ) ?: return CrossAppPauseResult(
                targetPlatform = DeliveryPlatform.UBER_EATS,
                outcome = CrossAppPauseOutcome.FAILED_CONTROL_NOT_FOUND,
                message = "Could not find Go Online or Resume button in Uber Driver"
            )
            if (!bridge.dispatchTap(resumeBtn)) {
                return CrossAppPauseResult(
                    targetPlatform = DeliveryPlatform.UBER_EATS,
                    outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                    message = "Failed to tap Resume/Go Online in Uber Driver"
                )
            }
            taps++
            repeat(verifyPollAttempts) {
                delay(verifyPollIntervalMs)
                val after = bridge.readPlatformSnapshot(DeliveryPlatform.UBER_EATS)
                if (!isUberStoppedOrOffline(after) && after.isReadableForeground && !after.isBlankOrError) {
                    return CrossAppPauseResult(
                        targetPlatform = DeliveryPlatform.UBER_EATS,
                        outcome = CrossAppPauseOutcome.RESUMED_VERIFIED,
                        message = "Uber Driver is back online",
                        tapsDispatched = taps
                    )
                }
            }
            return CrossAppPauseResult(
                targetPlatform = DeliveryPlatform.UBER_EATS,
                outcome = CrossAppPauseOutcome.FAILED_UNVERIFIED,
                message = "Could not confirm Uber Driver went back online",
                tapsDispatched = taps
            )
        } finally {
            if (returnToPlatform != null) {
                delay(250L)
                bridge.launchPlatformApp(returnToPlatform)
            }
        }
    }

    private suspend fun waitForPlatformSnapshot(
        bridge: CrossAppSwitchBridge,
        platform: DeliveryPlatform
    ): CapturedScreenSnapshot {
        delay(appSwitchWaitMs)
        var snap = bridge.readPlatformSnapshot(platform)
        if (!platform.matchesPackage(snap.packageName) || snap.isBlankOrError) {
            delay(uiStepWaitMs)
            snap = bridge.readPlatformSnapshot(platform)
        }
        return snap
    }

    internal fun isDoorDashPaused(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase(Locale.US)
        return lower.contains("dash paused") ||
            lower.contains("resume dash") ||
            lower.contains("resume dashing") ||
            lower.contains("paused for") ||
            lower.contains("you are paused") ||
            lower.contains("orders paused") ||
            snapshot.findControl("resume dash", "resume dashing") != null
    }

    internal fun isDoorDashNotDashing(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase(Locale.US)
        val hasActiveDashSignal = lower.contains("this dash") ||
            lower.contains("looking for orders") ||
            lower.contains("pause orders") ||
            lower.contains("pause dash") ||
            lower.contains("end dash")
        return !hasActiveDashSignal && (lower.contains("dash now") || lower.contains("schedule"))
    }

    internal fun isDoorDashOnActiveOrder(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase(Locale.US)
        return lower.contains("confirm pickup") ||
            lower.contains("arrived at store") ||
            lower.contains("complete delivery") ||
            lower.contains("drop-off instructions") ||
            lower.contains("pick up by") ||
            lower.contains("pickup by") ||
            lower.contains("deliver to") ||
            lower.contains("current task")
    }

    internal fun findDoorDashPauseControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? {
        return snapshot.findControlExcluding(
            keywords = listOf(
                "pause orders",
                "pause dash",
                "pause after delivery",
                "pause delivery",
                "pause_orders",
                "pause_dash",
                "pause"
            ),
            excludeKeywords = DOORDASH_FORBIDDEN_KEYWORDS
        )
    }

    private fun findDoorDashConfirmPauseControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? {
        val lower = snapshot.screenText.lowercase(Locale.US)
        if (!lower.contains("pause")) return null
        return snapshot.findControlExcluding(
            keywords = listOf("pause orders", "pause dash", "confirm pause", "yes, pause"),
            excludeKeywords = DOORDASH_FORBIDDEN_KEYWORDS
        )
    }

    private fun findDoorDashMenuControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? {
        return snapshot.findControlExcluding(
            keywords = listOf(
                "side menu",
                "open menu",
                "navigation menu",
                "dash options",
                "dash preferences",
                "menu",
                "settings",
                "options",
                "drawer"
            ),
            excludeKeywords = DOORDASH_FORBIDDEN_KEYWORDS + listOf("help", "safety", "support", "chat")
        )
    }

    internal fun isUberStoppedOrOffline(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase(Locale.US)
        return lower.contains("you're offline") ||
            lower.contains("go online") ||
            lower.contains("requests paused") ||
            lower.contains("trip requests paused") ||
            lower.contains("new requests stopped") ||
            lower.contains("resume requests") ||
            lower.contains("you're on a break") ||
            lower.contains("pit stop") ||
            snapshot.findControlExcluding(
                keywords = listOf("go online", "resume requests"),
                excludeKeywords = listOf("go offline")
            ) != null
    }

    internal fun isUberOnActiveOrder(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase(Locale.US)
        return lower.contains("confirm pickup") ||
            lower.contains("start delivery") ||
            lower.contains("complete delivery") ||
            lower.contains("verify order") ||
            lower.contains("meet at door") ||
            lower.contains("leave at door")
    }

    internal fun findUberStopRequestsControl(
        snapshot: CapturedScreenSnapshot,
        allowGoOffline: Boolean
    ): CapturedControlNode? {
        val preferred = snapshot.findControlExcluding(
            keywords = listOf(
                "stop new requests",
                "pause requests",
                "pause new requests",
                "take a break",
                "coffee",
                "pit stop",
                "ocr_stop_requests",
                "stop_requests",
                "pause_requests"
            ),
            excludeKeywords = UBER_FORBIDDEN_KEYWORDS + listOf("resume", "go online")
        )
        if (preferred != null) return preferred

        if (!allowGoOffline) return null
        return snapshot.findControlExcluding(
            keywords = listOf(
                "go offline",
                "offline",
                "ocr_go_offline",
                "go_offline",
                "btn_offline"
            ),
            excludeKeywords = UBER_FORBIDDEN_KEYWORDS + listOf("go online", "you're offline", "resume")
        )
    }

    private fun findUberDrawerOrMenuControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? {
        return snapshot.findControlExcluding(
            keywords = listOf(
                "trip planner",
                "you're online",
                "finding trips",
                "preferences",
                "more options",
                "menu",
                "status_bar"
            ),
            excludeKeywords = UBER_FORBIDDEN_KEYWORDS + listOf("help", "safety", "support")
        )
    }
}
