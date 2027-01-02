package com.example.dashwise.capture

import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.parser.OfferParser
import com.example.dashwise.parser.ParsedOffer

/**
 * Structured representation of UI controls and text nodes from a platform offer screen.
 * Includes optional screen bounds so AccessibilityService can dispatch a gesture tap fallback
 * if a custom DoorDash/Uber button ignores ACTION_CLICK.
 */
data class CapturedControlNode(
    val controlId: String,
    val label: String,
    val isClickable: Boolean,
    val isEnabled: Boolean,
    val boundsLeft: Int = 0,
    val boundsTop: Int = 0,
    val boundsRight: Int = 0,
    val boundsBottom: Int = 0,
    val packageName: String = ""
) {
    val hasValidBounds: Boolean
        get() = boundsRight > boundsLeft && boundsBottom > boundsTop

    val boundsWidth: Int
        get() = (boundsRight - boundsLeft).coerceAtLeast(0)

    val boundsHeight: Int
        get() = (boundsBottom - boundsTop).coerceAtLeast(0)

    val boundsArea: Long
        get() = boundsWidth.toLong() * boundsHeight.toLong()

    val isOversizedContainer: Boolean
        get() = hasValidBounds && ((boundsHeight > 420 && boundsWidth > 650) || boundsArea > 420_000L)

    val centerX: Float
        get() = (boundsLeft + boundsRight) / 2f

    val centerY: Float
        get() = (boundsTop + boundsBottom) / 2f
}

data class CapturedScreenSnapshot(
    val packageName: String,
    val screenText: String,
    val controls: List<CapturedControlNode> = emptyList(),
    val isReadableForeground: Boolean = true,
    val isBlankOrError: Boolean = false,
    val capturedAt: Long = System.currentTimeMillis(),
    val isFloatingOverlay: Boolean = false
) {
    companion object {
        private val COUNTDOWN_TIMER_SUFFIX_REGEX = Regex(
            """(?:\s*\(?\s*\d{1,2}:\d{2}\s*\)?|\s*\(?\s*\d{1,3}\s*s\s*\)?)\s*$""",
            RegexOption.IGNORE_CASE
        )
        private val MULTI_WHITESPACE_REGEX = Regex("""\s+""")

        internal fun normalizeActionLabel(raw: String): String {
            return raw.trim()
                .replace(COUNTDOWN_TIMER_SUFFIX_REGEX, "")
                .replace(MULTI_WHITESPACE_REGEX, " ")
                .trim()
        }
    }

    fun findControl(vararg keywords: String): CapturedControlNode? {
        return findControlExcluding(keywords = keywords.toList(), excludeKeywords = emptyList())
    }

    fun findControlExcluding(
        keywords: List<String>,
        excludeKeywords: List<String> = emptyList()
    ): CapturedControlNode? {
        val eligible = controls.filter { node ->
            val realControlId = node.controlId.takeUnless { it.startsWith("node_") }.orEmpty()
            node.isClickable && node.isEnabled && excludeKeywords.none { ex ->
                node.label.contains(ex, ignoreCase = true) ||
                    (realControlId.isNotEmpty() && realControlId.contains(ex, ignoreCase = true))
            }
        }
        if (eligible.isEmpty() || keywords.isEmpty()) return null

        // Score every matching candidate so compact, exact-label leaf buttons (including countdown
        // variants like "Accept 0:34" / "Decline 0:28") ALWAYS beat outer clickable wrapper containers
        // encountered earlier in pre-order accessibility DFS.
        var bestNode: CapturedControlNode? = null
        var bestScore = Int.MIN_VALUE

        for (node in eligible) {
            val trimmedLabel = node.label.trim()
            val normalizedLabel = normalizeActionLabel(trimmedLabel)
            val realControlId = node.controlId.takeUnless { it.startsWith("node_") }.orEmpty()
            var nodeBestMatchScore = Int.MIN_VALUE

            for ((kwIndex, kw) in keywords.withIndex()) {
                val matchTier = when {
                    trimmedLabel.equals(kw, ignoreCase = true) -> 400
                    normalizedLabel.isNotEmpty() && normalizedLabel.equals(kw, ignoreCase = true) -> 360
                    realControlId.isNotEmpty() && realControlId.contains(kw, ignoreCase = true) && trimmedLabel.length <= 28 -> 240
                    trimmedLabel.contains(kw, ignoreCase = true) || (realControlId.isNotEmpty() && realControlId.contains(kw, ignoreCase = true)) -> 130
                    else -> continue
                }
                val kwPriorityBonus = ((keywords.size - kwIndex).coerceAtLeast(0)) * 12
                val candidateMatchScore = matchTier + kwPriorityBonus
                if (candidateMatchScore > nodeBestMatchScore) {
                    nodeBestMatchScore = candidateMatchScore
                }
            }

            if (nodeBestMatchScore == Int.MIN_VALUE) continue

            var totalScore = nodeBestMatchScore
            if (node.isOversizedContainer) {
                totalScore -= 300
            } else if (node.hasValidBounds) {
                totalScore += 80
                totalScore -= (node.boundsArea / 15_000L).toInt().coerceAtMost(45)
            }
            if (trimmedLabel.length > 36) {
                totalScore -= 120
            } else {
                totalScore += (36 - trimmedLabel.length).coerceAtLeast(0)
            }
            if (node.controlId.isNotBlank() && !node.controlId.startsWith("node_")) {
                totalScore += 25
            }

            if (totalScore > bestScore) {
                bestScore = totalScore
                bestNode = node
            }
        }
        return bestNode
    }
}

interface PlatformAdapter {
    val platform: DeliveryPlatform
    val packageName: String
    val expectsTwoStepDecline: Boolean get() = false
    val supportsAutoAccept: Boolean get() = true
    val supportsAutoDecline: Boolean get() = true
    val expectsMultiStepAccept: Boolean get() = false
    fun matchesPackage(packageName: String): Boolean = platform.matchesPackage(packageName)
    fun isOfferScreen(snapshot: CapturedScreenSnapshot): Boolean
    fun shouldProbeWithOcr(snapshot: CapturedScreenSnapshot, recentNotification: Boolean): Boolean = false
    fun isAddOnScreen(snapshot: CapturedScreenSnapshot): Boolean
    fun isDeclineConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean
    fun isAcceptConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean = false
    fun isAcceptedPickupTransition(snapshot: CapturedScreenSnapshot): Boolean
    fun isUnassignedOrCanceledScreen(snapshot: CapturedScreenSnapshot): Boolean = false
    fun isIdleSearchingScreen(snapshot: CapturedScreenSnapshot): Boolean = false
    fun isEarningsSummaryScreen(snapshot: CapturedScreenSnapshot): Boolean = false
    fun extractCompletedOfferPayout(snapshot: CapturedScreenSnapshot): Double? = null
    fun findOfferCardControl(
        snapshot: CapturedScreenSnapshot,
        merchantHint: String? = null,
        payoutHint: Double? = null
    ): CapturedControlNode? = null
    fun findAcceptControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? =
        snapshot.findControlExcluding(
            keywords = listOf("accept", "claim"),
            excludeKeywords = listOf("acceptance rate", "offers accepted", "decline", "cancel", "reject", "dismiss")
        )
    fun findAcceptConfirmControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? = null
    fun findDeclineControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? =
        snapshot.findControlExcluding(
            keywords = listOf("decline", "dismiss", "reject", "close"),
            excludeKeywords = listOf("accept", "claim", "match")
        )
    fun findDeclineConfirmControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? =
        snapshot.findControlExcluding(
            keywords = listOf("decline offer", "decline order", "confirm decline", "yes, decline", "confirm_decline", "confirm", "decline", "yes"),
            excludeKeywords = listOf("view offer details", "offer details", "go back", "cancel", "keep", "resume", "accept", "acceptance rate", "no, ")
        )
    fun parseOffer(snapshot: CapturedScreenSnapshot, parser: OfferParser): ParsedOffer
}

class DoorDashAdapter : PlatformAdapter {
    override val platform: DeliveryPlatform = DeliveryPlatform.DOORDASH
    override val packageName: String = DeliveryPlatform.DOORDASH.packageName
    override val expectsTwoStepDecline: Boolean = true

    companion object {
        private val STANDALONE_ACCEPT_WORD = Regex("""\baccept\b""", RegexOption.IGNORE_CASE)
        private val STANDALONE_DECLINE_WORD = Regex("""\bdecline\b""", RegexOption.IGNORE_CASE)
        private val ADDON_PLUS_MILES = Regex("""\+\s*\d{1,2}(?:\.\d{1,2})?\s*(?:mi|miles|mile)\b""", RegexOption.IGNORE_CASE)
        private val THIS_OFFER_PAYOUT_REGEX = Regex(
            """this\s+offer[\s\^v⌄⌃•:\-]*\$\s*(\d{1,4}(?:\.\d{1,2})?)""",
            RegexOption.IGNORE_CASE
        )
        private val BASE_PAY_REGEX = Regex("""base\s+pay\D{0,16}\$\s*(\d{1,4}(?:\.\d{1,2})?)""", RegexOption.IGNORE_CASE)
        private val TIPS_SECTION_MONEY_REGEX = Regex("""\$\s*(\d{1,4}(?:\.\d{1,2})?)""")
        private val THIS_DASH_PILL_REGEX = Regex(
            """\$\s*(\d{1,4}\.\d{2})\s*(?:\n|\s)+this\s+dash\b""",
            RegexOption.IGNORE_CASE
        )
        private val THIS_DASH_LABEL_FIRST_REGEX = Regex(
            """this\s+dash(?:\s+so\s+far)?[\s:\-\n]*\$\s*(\d{1,4}\.\d{2})""",
            RegexOption.IGNORE_CASE
        )

        fun extractThisDashTotal(rawText: String): Double? {
            THIS_DASH_PILL_REGEX.find(rawText)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let {
                if (it in 0.0..5000.0) return it
            }
            THIS_DASH_LABEL_FIRST_REGEX.find(rawText)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let {
                if (it in 0.0..5000.0) return it
            }
            return null
        }
    }

    override fun isOfferScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()
        if (isDeclineConfirmationDialog(snapshot)) return false
        if (isEarningsSummaryScreen(snapshot)) return false

        val hasAcceptControl = findAcceptControl(snapshot) != null
        val hasDeclineControl = findDeclineControl(snapshot) != null
        if (isNonOfferDasherScreen(lower) && !hasAcceptControl) return false

        val hasMoney = lower.contains("$")
        val hasMiles = lower.contains(" mi") || lower.contains("mile")
        val hasAcceptWord = STANDALONE_ACCEPT_WORD.containsMatchIn(lower)
        val hasDeclineWord = STANDALONE_DECLINE_WORD.containsMatchIn(lower)
        val hasStrongOfferCue = hasAcceptControl ||
            hasDeclineControl ||
            hasAcceptWord ||
            hasDeclineWord ||
            lower.contains("new order") ||
            lower.contains("add to your route") ||
            lower.contains("on your route") ||
            lower.contains("guaranteed") ||
            lower.contains("incl. tips") ||
            lower.contains("total will be higher") ||
            lower.contains("total may be higher") ||
            lower.contains("high paying offer")

        // Require money + a real offer cue (never trigger on active delivery "Deliver by" or "Offers accepted" alone).
        // Allow OCR fallback only when genuine Accept + (Decline or mileage) controls are present.
        return (hasMoney && hasStrongOfferCue) ||
            (hasAcceptControl && (hasDeclineControl || hasMiles)) ||
            (hasAcceptWord && hasDeclineWord && hasMiles)
    }

    override fun isEarningsSummaryScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()
        val hasContinueDashing = lower.contains("continue dashing")
        val hasThisDashSoFar = lower.contains("this dash so far")
        val hasOffersAccepted = lower.contains("offers accepted")
        val hasTotalOnlineTime = lower.contains("total online time")
        val hasPayBreakdown = (lower.contains("doordash pay") && lower.contains("base pay")) ||
            (lower.contains("base pay") && lower.contains("customer tips"))
        val hasThisOfferTotal = lower.contains("this offer") && (hasContinueDashing || hasThisDashSoFar || hasPayBreakdown || hasOffersAccepted)

        val hasFinalSummaryMarker = hasContinueDashing ||
            hasThisDashSoFar ||
            (hasOffersAccepted && hasTotalOnlineTime)
        val hasActiveDeliveryCue = lower.contains("your route") ||
            lower.contains("stops remaining") ||
            lower.contains("next stop") ||
            lower.contains("current task") ||
            lower.contains("deliver by") ||
            lower.contains("deliver to") ||
            lower.contains("pick up by") ||
            lower.contains("pickup by") ||
            lower.contains("start delivery") ||
            lower.contains("arrived at") ||
            lower.contains("leave at door") ||
            lower.contains("hand it to me") ||
            lower.contains("call customer") ||
            lower.contains("text customer")
        if (!hasFinalSummaryMarker && hasActiveDeliveryCue) {
            return false
        }

        return hasFinalSummaryMarker ||
            hasThisOfferTotal ||
            hasPayBreakdown
    }

    override fun extractCompletedOfferPayout(snapshot: CapturedScreenSnapshot): Double? {
        // 1. Prefer the exact "This offer $XX.XX" figure (never "This dash so far" cumulative total or map +$1.00 peak pay)
        THIS_OFFER_PAYOUT_REGEX.find(snapshot.screenText)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { payout ->
            if (payout in 1.0..350.0) return payout
        }

        // 2. Fallback: sum "Base pay" + individual amounts under "Customer tips" if expanded
        val basePay = BASE_PAY_REGEX.find(snapshot.screenText)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val tipsIdx = snapshot.screenText.indexOf("customer tips", ignoreCase = true)
        if (basePay != null && basePay > 0.0 && tipsIdx >= 0) {
            val tipsSection = snapshot.screenText.substring(tipsIdx)
            val tipSum = TIPS_SECTION_MONEY_REGEX.findAll(tipsSection)
                .mapNotNull { it.groupValues.getOrNull(1)?.toDoubleOrNull() }
                .filter { it in 0.0..200.0 }
                .sum()
            val total = basePay + tipSum
            if (total in 1.0..350.0) return total
        }
        return null
    }

    private fun isNonOfferDasherScreen(lower: String): Boolean {
        return lower.contains("dash ended") ||
            lower.contains("end dash") ||
            lower.contains("continue dashing") ||
            lower.contains("this dash so far") ||
            lower.contains("offers accepted") ||
            lower.contains("total online time") ||
            lower.contains("doordash pay") ||
            lower.contains("customer tips") ||
            lower.contains("confirm pickup") ||
            lower.contains("arrived at store") ||
            lower.contains("arrived at customer") ||
            lower.contains("complete delivery steps") ||
            lower.contains("complete delivery") ||
            lower.contains("take photo of receipt") ||
            lower.contains("take drop-off photo") ||
            lower.contains("take photo") ||
            lower.contains("drop-off instructions") ||
            lower.contains("dropoff instructions") ||
            lower.contains("contact customer") ||
            lower.contains("call customer") ||
            lower.contains("text customer") ||
            lower.contains("jump to this task") ||
            lower.contains("current task") ||
            lower.contains("start pickup") ||
            lower.contains("your route") ||
            lower.contains("stops remaining") ||
            lower.contains("frequently missed") ||
            lower.contains("pause after last stop") ||
            lower.contains("current dash") ||
            lower.contains("pick up by") ||
            lower.contains("pickup by") ||
            lower.contains("looking for orders") ||
            lower.contains("looking for offers") ||
            lower.contains("finding offers") ||
            lower.contains("finding orders") ||
            lower.contains("hotspots nearby") ||
            lower.contains("pause orders") ||
            (lower.contains("deliver to") && !lower.contains("guaranteed") && !lower.contains("incl. tips")) ||
            ((lower.contains("leave at door") || lower.contains("hand it to me")) && !lower.contains("$"))
    }

    override fun isUnassignedOrCanceledScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()
        // Never treat a decline-offer modal as canceling an active delivery
        if (isDeclineConfirmationDialog(snapshot) || isOfferScreen(snapshot)) return false
        return lower.contains("order unassigned") ||
            lower.contains("offer unassigned") ||
            lower.contains("order has been unassigned") ||
            lower.contains("offer has been unassigned") ||
            lower.contains("successfully unassigned") ||
            lower.contains("unassigned from this order") ||
            lower.contains("unassigned from this delivery") ||
            lower.contains("you unassigned") ||
            lower.contains("you've been unassigned") ||
            lower.contains("removed from your dash") ||
            lower.contains("order was canceled") ||
            lower.contains("order was cancelled") ||
            lower.contains("order canceled") ||
            lower.contains("order cancelled") ||
            lower.contains("offer canceled") ||
            lower.contains("offer cancelled") ||
            lower.contains("this order has been canceled") ||
            lower.contains("this order has been cancelled") ||
            lower.contains("delivery canceled") ||
            lower.contains("delivery cancelled") ||
            lower.contains("no longer assigned")
    }

    override fun isIdleSearchingScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        if (isOfferScreen(snapshot) || isEarningsSummaryScreen(snapshot) || isDeclineConfirmationDialog(snapshot)) {
            return false
        }
        val lower = snapshot.screenText.lowercase()
        val hasSearchingCue = lower.contains("looking for offers") ||
            lower.contains("finding offers") ||
            lower.contains("looking for orders") ||
            lower.contains("finding orders")
        if (!hasSearchingCue) return false

        val hasActiveDeliveryCue = lower.contains("in progress") ||
            lower.contains("pick up by") ||
            lower.contains("pickup by") ||
            lower.contains("pick up at") ||
            lower.contains("pickup at") ||
            lower.contains("deliver by") ||
            lower.contains("deliver to") ||
            lower.contains("your route") ||
            lower.contains("start pickup") ||
            lower.contains("start shopping") ||
            lower.contains("confirm pickup") ||
            lower.contains("waiting for order") ||
            lower.contains("leave at door") ||
            lower.contains("hand it to me") ||
            lower.contains("complete delivery") ||
            OfferParser.extractDoorDashRouteDropoffCount(snapshot.screenText) > 0 ||
            OfferParser.extractDoorDashRoutePickups(snapshot.screenText).isNotEmpty()
        return !hasActiveDeliveryCue
    }

    override fun isAddOnScreen(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        if (isNonOfferDasherScreen(lower) && findAcceptControl(snapshot) == null) {
            return false
        }
        if (lower.contains("add to your route") ||
            lower.contains("on your route") ||
            lower.contains("add-on") ||
            lower.contains("additional order") ||
            lower.contains("additional delivery")
        ) {
            return true
        }
        // Only treat "+$" as an add-on when paired with "+X mi" or "+X stop", never a standalone map "+$1.00" Peak Pay chip!
        return lower.contains("+$") &&
            (ADDON_PLUS_MILES.containsMatchIn(lower) || lower.contains("+1 stop") || lower.contains("+1 order"))
    }

    override fun isDeclineConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        val hasConfirmControl = findDeclineConfirmControl(snapshot) != null
        val hasExplicitPrompt = lower.contains("are you sure you want to decline") ||
            lower.contains("decline this order") ||
            lower.contains("decline this offer") ||
            lower.contains("declining this order") ||
            lower.contains("declining this offer") ||
            lower.contains("confirm decline") ||
            lower.contains("acceptance rate will drop") ||
            lower.contains("does not lower acceptance rate") ||
            lower.contains("lowers acceptance rate") ||
            lower.contains("your acceptance rate") ||
            lower.contains("qualify for dasher rewards") ||
            lower.contains("why are you declining") ||
            lower.contains("reason for declining") ||
            lower.contains("if you decline") ||
            (lower.contains("are you sure") && hasConfirmControl) ||
            ((lower.contains("view offer details") ||
                lower.contains("keep this offer") ||
                lower.contains("keep this order") ||
                lower.contains("keep offer") ||
                lower.contains("keep order")) && hasConfirmControl) ||
            snapshot.findControl("confirm_decline", "decline_confirm", "decline order", "decline offer", "yes, decline") != null

        if (hasExplicitPrompt) return true

        // Modern DoorDash Dasher bottom sheet: shows a "Decline" / "Decline offer 0:14" button paired with
        // "View offer details" / "Go back" / "Keep" / "Cancel" and NO "Accept" button
        val hasBackOrCancel = lower.contains("view offer details") ||
            lower.contains("go back") ||
            lower.contains("keep offer") ||
            lower.contains("keep order") ||
            lower.contains("keep dashing") ||
            snapshot.findControl("view offer details", "go back", "cancel") != null
        val hasAcceptOfferBtn = findAcceptControl(snapshot) != null
        return hasConfirmControl && hasBackOrCancel && !hasAcceptOfferBtn
    }

    override fun isAcceptedPickupTransition(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("directions") ||
            lower.contains("arrived at store") ||
            lower.contains("arrived at merchant") ||
            lower.contains("arrived at restaurant") ||
            lower.contains("arrived at pickup") ||
            lower.contains("head to") ||
            lower.contains("pickup by") ||
            lower.contains("pick up by") ||
            lower.contains("pickup at") ||
            lower.contains("pick up at") ||
            lower.contains("store notes") ||
            lower.contains("confirm pickup") ||
            lower.contains("jump to this task") ||
            lower.contains("current task") ||
            lower.contains("start pickup") ||
            lower.contains("your route") ||
            lower.contains("waiting for order") ||
            lower.contains("order accepted") ||
            lower.contains("start shopping") ||
            lower.contains("navigate") ||
            (lower.contains("deliver by") && !isOfferScreen(snapshot)) ||
            ((lower.contains("arrived") || snapshot.findControl("arrived") != null) &&
                !isOfferScreen(snapshot) &&
                !isDeclineConfirmationDialog(snapshot) &&
                !isEarningsSummaryScreen(snapshot))
    }

    override fun findAcceptControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? {
        return snapshot.findControlExcluding(
            keywords = listOf("accept", "accept_button", "accept_order", "accept_offer", "btn_accept"),
            excludeKeywords = listOf("acceptance rate", "offers accepted", "accepted", "decline", "cancel", "reject", "go back")
        )
    }

    override fun findDeclineControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? {
        return snapshot.findControlExcluding(
            keywords = listOf("decline", "decline_button", "decline_order", "decline_offer", "btn_decline", "reject", "dismiss"),
            excludeKeywords = listOf("accept", "go back", "keep")
        )
    }

    override fun findDeclineConfirmControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? {
        // Priority order: explicit confirm/decline-offer buttons (including "Decline offer 0:14"), then standalone "Decline", then "Yes"
        val explicit = snapshot.findControlExcluding(
            keywords = listOf(
                "decline offer",
                "decline order",
                "confirm decline",
                "yes, decline",
                "confirm_decline",
                "decline_confirm",
                "confirm_button",
                "btn_confirm"
            ),
            excludeKeywords = listOf(
                "view offer details",
                "offer details",
                "go back",
                "cancel",
                "keep",
                "resume",
                "accept",
                "acceptance rate",
                "dasher rewards"
            )
        )
        if (explicit != null) return explicit

        // On DoorDash's bottom confirmation sheet, the confirm button is often labeled "Decline" or "Decline offer 0:14"
        // and positioned lower on screen than the top-right Decline text; prefer the bottom-most compact button.
        val matchingDeclines = snapshot.controls.filter { node ->
            val normalized = CapturedScreenSnapshot.normalizeActionLabel(node.label)
            node.isClickable && node.isEnabled &&
                node.label.length <= 36 &&
                (normalized.equals("decline", ignoreCase = true) ||
                    node.label.contains("decline", ignoreCase = true) ||
                    normalized.equals("confirm", ignoreCase = true) ||
                    normalized.equals("yes", ignoreCase = true) ||
                    node.controlId.contains("decline", ignoreCase = true) ||
                    node.controlId.contains("confirm", ignoreCase = true)) &&
                !node.label.contains("view offer", ignoreCase = true) &&
                !node.label.contains("offer details", ignoreCase = true) &&
                !node.label.contains("go back", ignoreCase = true) &&
                !node.label.contains("cancel", ignoreCase = true) &&
                !node.label.contains("keep", ignoreCase = true) &&
                !node.label.contains("accept", ignoreCase = true) &&
                !node.label.contains("dasher rewards", ignoreCase = true)
        }
        val compactMatches = matchingDeclines.filterNot { it.isOversizedContainer }
        val pool = compactMatches.ifEmpty { matchingDeclines }
        return pool.maxByOrNull { it.boundsTop } ?: pool.firstOrNull()
    }

    override fun parseOffer(snapshot: CapturedScreenSnapshot, parser: OfferParser): ParsedOffer {
        return parser.parse(
            rawText = snapshot.screenText,
            platformHint = DeliveryPlatform.DOORDASH,
            explicitAddOnHint = isAddOnScreen(snapshot)
        )
    }
}

class UberEatsAdapter : PlatformAdapter {
    override val platform: DeliveryPlatform = DeliveryPlatform.UBER_EATS
    override val packageName: String = DeliveryPlatform.UBER_EATS.packageName
    override val supportsAutoAccept: Boolean = false
    override val supportsAutoDecline: Boolean = false
    override val expectsMultiStepAccept: Boolean = false

    companion object {
        private val UBER_ADDON_PLUS_MILES = Regex("""\+\s*\d{1,2}(?:\.\d{1,2})?\s*(?:mi|miles|mile)\b""", RegexOption.IGNORE_CASE)
        private val UBER_ADDON_PLUS_MINS = Regex("""\+\s*\d{1,3}\s*(?:min|mins|minute|minutes)\b""", RegexOption.IGNORE_CASE)
        private val STANDALONE_ACCEPT_WORD = Regex("""\baccept\b""", RegexOption.IGNORE_CASE)
        private val STANDALONE_MATCH_WORD = Regex("""\bmatch\b""", RegexOption.IGNORE_CASE)
        private val UBER_MI_UNIT_REGEX = Regex("""\b\d{1,3}(?:\.\d{1,2})?\s*(?:mi|miles|mile)\b""", RegexOption.IGNORE_CASE)
        private val UBER_MIN_UNIT_REGEX = Regex("""\b\d{1,3}\s*(?:min|mins|minute|minutes)\b""", RegexOption.IGNORE_CASE)
        private val UBER_TIME_DISTANCE_REGEX = Regex(
            """(?:\d{1,3}\s*(?:min|mins|minute|minutes)\s*\(\s*\+?\d{1,3}(?:\.\d{1,2})?\s*(?:mi|miles|mile)\s*\)|\(\s*\+?\d{1,3}(?:\.\d{1,2})?\s*(?:mi|miles|mile)\s*\)\s*total|\b\d{1,3}(?:\.\d{1,2})?\s*(?:mi|miles|mile)\s*total\b)""",
            RegexOption.IGNORE_CASE
        )
        private val UBER_COMPLETED_PAYOUT_REGEX = Regex(
            """(?:you earned|trip earnings|delivery earnings|estimated earnings|your earnings|final payout)\D{0,18}\$\s*(\d{1,4}(?:\.\d{1,2})?)""",
            RegexOption.IGNORE_CASE
        )
    }

    override fun isOfferScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()
        if (isDeclineConfirmationDialog(snapshot)) return false
        if (isEarningsSummaryScreen(snapshot)) return false

        val hasAcceptControl = findAcceptControl(snapshot) != null
        val hasInterestedButton = lower.contains("i'm interested") ||
            lower.contains("im interested") ||
            snapshot.controls.any {
                it.label.contains("i'm interested", ignoreCase = true) ||
                    it.label.contains("im interested", ignoreCase = true)
            }
        val hasDeclineControl = findDeclineControl(snapshot) != null
        val hasMoney = lower.contains("$")
        val hasMiles = UBER_MI_UNIT_REGEX.containsMatchIn(lower)
        val hasMinutes = UBER_MIN_UNIT_REGEX.containsMatchIn(lower)
        val hasTimeDistanceBadge = UBER_TIME_DISTANCE_REGEX.containsMatchIn(lower)
        val hasAddOnCue = isAddOnScreen(snapshot)
        val hasDeliveryTypeWord = lower.contains("delivery") ||
            lower.contains("shop & deliver") ||
            lower.contains("shop and deliver") ||
            lower.contains("shop & pay") ||
            lower.contains("shop and pay") ||
            lower.contains("package") ||
            lower.contains("connect") ||
            lower.contains("courier")

        // Explicit live-offer cues that prove an incoming Uber Driver offer card is on screen
        // even when an active delivery screen ("Confirm pickup", "Start delivery") is underneath.
        val hasExplicitOfferCue = hasAcceptControl ||
            hasInterestedButton ||
            lower.contains("exclusive") ||
            lower.contains("trip radar") ||
            lower.contains("includes expected tip") ||
            lower.contains("incl. expected tip") ||
            lower.contains("guaranteed (incl. tip)") ||
            lower.contains("incl. tip") ||
            lower.contains("expected tip") ||
            lower.contains("upfront tip") ||
            lower.contains("est. tip") ||
            lower.contains("tap to accept") ||
            lower.contains("tap to match") ||
            STANDALONE_ACCEPT_WORD.containsMatchIn(lower) ||
            STANDALONE_MATCH_WORD.containsMatchIn(lower) ||
            hasAddOnCue ||
            (hasMoney && hasTimeDistanceBadge)

        // Hard non-offer screens (offline, wallet, earnings activity, active delivery pickup/dropoff):
        // require an explicit offer/add-on cue so active navigation never triggers a false offer.
        if (isHardNonOfferUberScreen(lower) && !hasExplicitOfferCue) return false

        // When Uber Driver's online map ("Finding trips" / "You're online") sits behind a modern
        // offer card, the offer card itself always contributes money + miles/mins (or delivery type),
        // whereas the idle online map never displays both miles & minutes!
        val hasOfferCue = hasExplicitOfferCue ||
            hasDeclineControl ||
            (hasMiles && hasMinutes) ||
            (hasDeliveryTypeWord && (hasMiles || hasMinutes))

        // Allow OCR fallback if Uber Driver's Accept / Match / I'm interested button + distance/cue appear even without $ in accessibility nodes
        return (hasMoney && hasOfferCue) ||
            ((hasAcceptControl || hasInterestedButton) && (hasMiles || hasMinutes || hasDeclineControl || hasDeliveryTypeWord || lower.contains("exclusive") || lower.contains("trip radar")))
    }

    override fun shouldProbeWithOcr(
        snapshot: CapturedScreenSnapshot,
        recentNotification: Boolean
    ): Boolean {
        if (isOfferScreen(snapshot)) return false
        if (isDeclineConfirmationDialog(snapshot)) return false
        if (isEarningsSummaryScreen(snapshot)) return false

        val lower = snapshot.screenText.lowercase()
        val isOfflineOrAccount = lower.contains("you're offline") ||
            lower.contains("go online") ||
            lower.contains("cash out") ||
            lower.contains("wallet") ||
            lower.contains("earnings activity")
        if (isOfflineOrAccount && !snapshot.isFloatingOverlay) return false

        // Always probe when Uber Driver pops a substantial floating "Appear on top" overlay window
        // or right after an Uber Driver offer notification arrived (even if Accessibility text is empty/obfuscated).
        if (snapshot.isFloatingOverlay || recentNotification) return true

        // On active delivery screens (without a recent notification or floating overlay), only probe
        // if an offer-like hint or Accept control is already peeking through.
        val hasPartialOfferHint = findAcceptControl(snapshot) != null ||
            findDeclineControl(snapshot) != null ||
            lower.contains("exclusive") ||
            lower.contains("trip radar") ||
            lower.contains("shop & deliver") ||
            lower.contains("shop and deliver") ||
            lower.contains("guaranteed (incl. tip)") ||
            lower.contains("incl. tip") ||
            lower.contains("i'm interested") ||
            lower.contains("im interested") ||
            lower.contains("expected tip") ||
            lower.contains("upfront tip") ||
            lower.contains("add delivery") ||
            lower.contains("+$")
        if (isHardNonOfferUberScreen(lower)) {
            return hasPartialOfferHint
        }

        // Avoid idle OCR polling on "Finding trips" / "You're online" map screens when no offer
        // notification, floating overlay, or partial offer cue is present.
        return hasPartialOfferHint
    }

    override fun isEarningsSummaryScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()
        // CRITICAL: Uber Driver's home map ALWAYS renders a persistent top pill ("Today's earnings" /
        // "Last trip") behind incoming offer cards. Never treat those map pills as a trip summary,
        // and never classify a screen showing an active incoming offer card as an earnings summary!
        val hasLiveOfferMarkers = findAcceptControl(snapshot) != null ||
            lower.contains("exclusive") ||
            lower.contains("trip radar") ||
            lower.contains("shop & deliver") ||
            lower.contains("shop and deliver") ||
            lower.contains("guaranteed (incl. tip)") ||
            lower.contains("incl. tip") ||
            lower.contains("i'm interested") ||
            lower.contains("im interested") ||
            lower.contains("includes expected tip") ||
            lower.contains("incl. expected tip") ||
            lower.contains("tap to accept") ||
            lower.contains("tap to match")
        if (hasLiveOfferMarkers) return false

        val isExplicitCompletion = lower.contains("trip complete") ||
            lower.contains("delivery complete") ||
            lower.contains("delivery completed") ||
            lower.contains("order delivered") ||
            lower.contains("thanks for delivering")
        val isEarningsBreakdown = (lower.contains("you earned") ||
            lower.contains("trip earnings") ||
            lower.contains("delivery earnings") ||
            lower.contains("fare breakdown")) &&
            !lower.contains("finding trips") &&
            !lower.contains("go online") &&
            !lower.contains("you're offline")

        return isExplicitCompletion || isEarningsBreakdown
    }

    override fun extractCompletedOfferPayout(snapshot: CapturedScreenSnapshot): Double? {
        UBER_COMPLETED_PAYOUT_REGEX.find(snapshot.screenText)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { payout ->
            if (payout in 1.0..350.0) return payout
        }
        return null
    }

    private fun isHardNonOfferUberScreen(lower: String): Boolean {
        return lower.contains("you're offline") ||
            lower.contains("go online") ||
            lower.contains("cash out") ||
            lower.contains("wallet") ||
            lower.contains("earnings activity") ||
            lower.contains("start delivery") ||
            lower.contains("complete delivery") ||
            lower.contains("confirm pickup") ||
            lower.contains("verify order") ||
            lower.contains("proceed to checkout") ||
            lower.contains("picked up") ||
            lower.contains("leave at door") ||
            lower.contains("meet at door") ||
            lower.contains("meet outside") ||
            lower.contains("take photo") ||
            lower.contains("contact customer") ||
            lower.contains("waybill")
    }

    override fun isAddOnScreen(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        if (lower.contains("add delivery") ||
            lower.contains("add to route") ||
            lower.contains("add to your route") ||
            lower.contains("additional delivery") ||
            lower.contains("additional order") ||
            lower.contains("add-on") ||
            lower.contains("+1 delivery") ||
            lower.contains("+1 stop")
        ) {
            return true
        }
        return lower.contains("+$") &&
            (UBER_ADDON_PLUS_MILES.containsMatchIn(lower) || UBER_ADDON_PLUS_MINS.containsMatchIn(lower))
    }

    override fun isDeclineConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("are you sure you want to decline") ||
            lower.contains("decline this request") ||
            lower.contains("decline this delivery")
    }

    override fun isAcceptedPickupTransition(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        // Never treat a rejected Trip Radar result or an unchanged offer screen as an accepted pickup
        if (lower.contains("all requests taken") ||
            lower.contains("another driver") ||
            lower.contains("no longer available") ||
            lower.contains("trip unavailable")
        ) {
            return false
        }
        if (isOfferScreen(snapshot)) return false

        return lower.contains("navigate") ||
            lower.contains("pick up") ||
            lower.contains("pickup") ||
            lower.contains("head to") ||
            lower.contains("start shopping") ||
            lower.contains("confirm pickup") ||
            lower.contains("verify order") ||
            lower.contains("start delivery") ||
            lower.contains("matching") ||
            lower.contains("matching you to") ||
            lower.contains("trip accepted") ||
            lower.contains("waybill") ||
            lower.contains("arrived")
    }

    override fun findAcceptControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? {
        return snapshot.findControlExcluding(
            keywords = listOf(
                "accept",
                "tap to accept",
                "accept delivery",
                "accept trip",
                "match",
                "tap to match",
                "match trip",
                "select",
                "request",
                "ocr_accept",
                "accept_button",
                "offer_accept",
                "confirm_offer",
                "accept_offer",
                "upfront_accept",
                "dispatch_accept",
                "trip_radar_match"
            ),
            excludeKeywords = listOf("acceptance rate", "offers accepted", "decline", "reject", "dismiss", "cancel", "no thanks")
        )
    }

    override fun findDeclineControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? {
        // 1. Uber Driver uses an "X" / "Close" / "Dismiss" / "Decline" / "No thanks" button on offer cards
        val explicit = snapshot.findControlExcluding(
            keywords = listOf(
                "decline",
                "reject",
                "dismiss",
                "no thanks",
                "skip",
                "pass",
                "close",
                "x",
                "✕",
                "×",
                "ocr_decline",
                "decline_button",
                "reject_button",
                "dismiss_button",
                "close_button",
                "offer_reject",
                "offer_decline",
                "cancel_offer"
            ),
            excludeKeywords = listOf("accept", "match", "claim", "confirm_offer")
        )
        if (explicit != null) return explicit

        // 2. Unlabeled icon button with explicit close/reject/dismiss viewId
        snapshot.controls.firstOrNull { node ->
            node.isClickable && node.isEnabled &&
                node.hasValidBounds &&
                (node.label.isBlank() || node.label.length <= 2) &&
                (node.controlId.contains("close", ignoreCase = true) ||
                    node.controlId.contains("cancel", ignoreCase = true) ||
                    node.controlId.contains("reject", ignoreCase = true) ||
                    node.controlId.contains("decline", ignoreCase = true) ||
                    node.controlId.contains("dismiss", ignoreCase = true))
        }?.let { return it }

        // 3. Geometric fallback for Uber Driver's unlabeled top-right circular "X" dismiss icon:
        // locate a small, roughly square clickable icon positioned in the upper-right area above the Accept/Match button.
        val acceptNode = findAcceptControl(snapshot)?.takeIf { it.hasValidBounds } ?: return null
        val geometricCandidates = snapshot.controls.filter { node ->
            if (!node.isClickable || !node.isEnabled || !node.hasValidBounds) return@filter false
            if (node == acceptNode) return@filter false
            if (node.label.isNotBlank() && node.label.trim().length > 2) return@filter false
            val w = node.boundsRight - node.boundsLeft
            val h = node.boundsBottom - node.boundsTop
            val minDim = minOf(w, h)
            val maxDim = maxOf(w, h)
            val isSmallIcon = w in 32..260 && h in 32..260 && minDim * 2 >= maxDim
            val isUpperRightAboveAccept = node.boundsRight >= acceptNode.boundsRight - 180 &&
                node.boundsBottom <= acceptNode.boundsTop + 20 &&
                node.boundsTop >= (acceptNode.boundsTop - 1300).coerceAtLeast(0)
            isSmallIcon && isUpperRightAboveAccept
        }
        return geometricCandidates.maxByOrNull { it.boundsRight - it.boundsTop }
    }

    override fun parseOffer(snapshot: CapturedScreenSnapshot, parser: OfferParser): ParsedOffer {
        return parser.parse(
            rawText = snapshot.screenText,
            platformHint = DeliveryPlatform.UBER_EATS,
            explicitAddOnHint = isAddOnScreen(snapshot)
        )
    }
}

class ShiptAdapter : PlatformAdapter {
    override val platform: DeliveryPlatform = DeliveryPlatform.SHIPT
    override val packageName: String = DeliveryPlatform.SHIPT.packageName
    override val supportsAutoAccept: Boolean = false
    override val supportsAutoDecline: Boolean = false
    override val expectsMultiStepAccept: Boolean = false

    override fun isOfferScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()
        if (isAcceptConfirmationDialog(snapshot)) return false
        // Never treat active Shipt shopping, review, or drop-off screens as incoming offers
        if (isActiveOrderOrDeliveryScreen(lower) || isCompletionScreen(lower)) {
            return false
        }
        val hasMoney = lower.contains("$")
        if (!hasMoney) return false

        // Shipt must only rate when the driver selects an offer and opens the detail card (not Open Metro / list screens)
        val hasClaimAction = snapshot.findControlExcluding(
            keywords = listOf("claim order", "claim bundle", "claim offer", "claim delivery"),
            excludeKeywords = listOf("decline", "dismiss", "cancel", "drop", "release", "unclaim", "claimed", "claiming")
        ) != null ||
            snapshot.controls.any { node ->
                node.isClickable && node.isEnabled &&
                    CapturedScreenSnapshot.normalizeActionLabel(node.label).equals("claim", ignoreCase = true)
            } ||
            lower.contains("claim order") ||
            lower.contains("claim bundle") ||
            lower.contains("claim offer") ||
            lower.contains("claim delivery")

        val hasDetailSheetMarkers = lower.contains("shop at") ||
            lower.contains("deliver to") ||
            lower.contains("deliver between") ||
            lower.contains("shop & deliver") ||
            lower.contains("shop and deliver") ||
            lower.contains("delivery only") ||
            lower.contains("promo pay") ||
            lower.contains("est tip") ||
            lower.contains("est. tip") ||
            lower.contains("plus $") ||
            lower.contains("total item") ||
            lower.contains("min est") ||
            lower.contains("est. total")

        if (hasClaimAction && hasDetailSheetMarkers) {
            return true
        }
        return false
    }

    override fun isAddOnScreen(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("bundle") || lower.contains("+$")
    }

    override fun isDeclineConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean = false

    override fun isAcceptConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()
        val hasExplicitClaimConfirmText = lower.contains("confirm claim") ||
            lower.contains("claim this order") ||
            lower.contains("claim this bundle") ||
            lower.contains("claim order?") ||
            lower.contains("claim bundle?") ||
            lower.contains("are you sure you want to claim") ||
            lower.contains("confirm you want to claim") ||
            lower.contains("confirm that you're claiming") ||
            lower.contains("confirm order") ||
            lower.contains("yes, claim") ||
            lower.contains("by claiming") ||
            lower.contains("commit to delivering")
        if (hasExplicitClaimConfirmText) return true

        // Fallback: genuine Shipt modal confirmation dialog with exact Cancel/No and Confirm/Yes buttons.
        // Never match synthetic node_* IDs, substrings like "promo"/"notes", or the plain "Claim order" sheet button.
        val hasCancel = snapshot.controls.any { node ->
            if (!node.isClickable || !node.isEnabled) return@any false
            val lbl = CapturedScreenSnapshot.normalizeActionLabel(node.label).lowercase()
            lbl in setOf("cancel", "never mind", "go back", "no", "no thanks", "not now")
        }
        val hasConfirm = snapshot.controls.any { node ->
            if (!node.isClickable || !node.isEnabled) return@any false
            val lbl = CapturedScreenSnapshot.normalizeActionLabel(node.label).lowercase()
            lbl in setOf("confirm", "confirm claim", "confirm order", "yes, claim", "yes")
        }
        return hasCancel && hasConfirm && (lower.contains("claim") || lower.contains("confirm"))
    }

    override fun isAcceptedPickupTransition(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        if (isAcceptConfirmationDialog(snapshot)) return false
        val lower = snapshot.screenText.lowercase()
        if (lower.contains("no longer available") ||
            lower.contains("already claimed") ||
            lower.contains("order taken") ||
            lower.contains("unable to claim")
        ) {
            return false
        }
        return lower.contains("start shop") ||
            lower.contains("head to store") ||
            lower.contains("shopping list") ||
            lower.contains("shopped items") ||
            lower.contains("order claimed") ||
            lower.contains("you claimed") ||
            lower.contains("claimed order") ||
            lower.contains("drop order") ||
            lower.contains("release order") ||
            lower.contains("contact member") ||
            lower.contains("process order") ||
            (lower.contains("my orders") && findAcceptControl(snapshot) == null && !lower.contains("open metro"))
    }

    override fun findOfferCardControl(
        snapshot: CapturedScreenSnapshot,
        merchantHint: String?,
        payoutHint: Double?
    ): CapturedControlNode? {
        val excludedChrome = listOf(
            "open metro",
            "available orders",
            "my orders",
            "schedule",
            "profile",
            "menu",
            "filter",
            "sort",
            "refresh",
            "settings",
            "help",
            "back",
            "close",
            "decline",
            "cancel",
            "claim"
        )
        val merchantLower = merchantHint?.trim()?.lowercase()?.takeIf {
            it.length >= 3 && !OfferParser.isUiChromeLabel(it)
        }
        val payoutExact = payoutHint?.let { String.format(java.util.Locale.US, "$%.2f", it) }
        val payoutWhole = payoutHint?.let { "$${it.toInt()}" }

        val candidates = snapshot.controls.filter { node ->
            if (!node.isClickable || !node.isEnabled) return@filter false
            val lbl = node.label.trim().lowercase()
            if (lbl.isEmpty() && !node.controlId.contains("card", ignoreCase = true) &&
                !node.controlId.contains("offer", ignoreCase = true) &&
                !node.controlId.contains("order", ignoreCase = true)
            ) {
                return@filter false
            }
            excludedChrome.none { ex -> lbl == ex || (lbl.length <= ex.length + 4 && lbl.contains(ex)) }
        }
        if (candidates.isEmpty()) return null

        var best: CapturedControlNode? = null
        var bestScore = Int.MIN_VALUE
        for (node in candidates) {
            val lbl = node.label.trim().lowercase()
            val id = node.controlId.lowercase()
            var score = 0
            if (merchantLower != null && lbl.contains(merchantLower)) score += 60
            if (payoutExact != null && lbl.contains(payoutExact)) score += 60
            else if (payoutWhole != null && lbl.contains(payoutWhole)) score += 35
            if (lbl.contains("$")) score += 25
            if (lbl.contains("item") || lbl.contains("mi") || lbl.contains("est")) score += 20
            if (id.contains("offer") || id.contains("order_card") || id.contains("metro") || id.contains("card")) score += 25
            // Prefer reasonable card height over full-screen list container
            if (node.hasValidBounds && node.boundsHeight in 120..900) score += 15
            if (score > 0 && score > bestScore) {
                bestScore = score
                best = node
            }
        }
        return best
    }

    override fun findAcceptControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? {
        return snapshot.findControlExcluding(
            keywords = listOf("claim order", "claim bundle", "claim offer", "claim", "accept"),
            excludeKeywords = listOf("decline", "dismiss", "cancel", "drop", "release", "unclaim", "claimed", "claiming")
        )
    }

    override fun findAcceptConfirmControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? {
        return snapshot.findControlExcluding(
            keywords = listOf(
                "confirm claim",
                "yes, claim",
                "confirm order",
                "confirm",
                "claim order",
                "claim bundle",
                "claim",
                "yes"
            ),
            excludeKeywords = listOf(
                "cancel",
                "go back",
                "never mind",
                "dismiss",
                "decline",
                "drop",
                "release",
                "unclaim",
                "no,",
                "no thanks"
            )
        )
    }

    override fun findDeclineControl(snapshot: CapturedScreenSnapshot): CapturedControlNode? = null

    fun isMarkAsDeliveredScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()
        return lower.contains("mark as delivered") ||
            lower.contains("slide to deliver") ||
            lower.contains("swipe to deliver")
    }

    fun isCompletionScreen(lower: String): Boolean {
        return lower.contains("order delivered") ||
            lower.contains("marked as delivered") ||
            lower.contains("delivery complete") ||
            lower.contains("order complete") ||
            lower.contains("great job") ||
            lower.contains("nice work") ||
            lower.contains("delivery confirmed") ||
            lower.contains("pay earned")
    }

    override fun extractCompletedOfferPayout(snapshot: CapturedScreenSnapshot): Double? {
        val text = snapshot.screenText
        if (text.isBlank()) return null

        // 1. Shipt combined pay + est tip line (e.g. "$7 plus $0 est tip" or "$8.65 pay plus $0 est tip")
        val payPlusTipRegex = Regex(
            """\$\s*(\d{1,4}(?:\.\d{1,2})?)\s*(?:(?:est\.?\s*)?pay\s*)?(?:plus|\+)\s*\$\s*(\d{1,4}(?:\.\d{1,2})?)\s*(?:est\.?\s*)?tip""",
            RegexOption.IGNORE_CASE
        )
        payPlusTipRegex.find(text)?.let { match ->
            val base = match.groupValues[1].toDoubleOrNull()
            val tip = match.groupValues[2].toDoubleOrNull() ?: 0.0
            if (base != null && base > 0.0) {
                return base + tip
            }
        }

        // 2. Explicit labeled payout amounts on Shipt completion / receipt screens
        val labeledRegex = Regex(
            """(?:pay earned|order pay|total pay|final pay(?:out)?|you earned|total earned|your earnings|delivery earnings|est\.?\s*pay|order total)\D{0,18}\$\s*(\d{1,4}(?:\.\d{1,2})?)""",
            RegexOption.IGNORE_CASE
        )
        labeledRegex.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.takeIf { it > 0.0 }?.let {
            return it
        }

        // 3. Amount immediately followed by "pay" (e.g. "$18.45 pay")
        val trailingPayRegex = Regex(
            """\$\s*(\d{1,4}(?:\.\d{1,2})?)\s*(?:est\.?\s*)?pay\b""",
            RegexOption.IGNORE_CASE
        )
        trailingPayRegex.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.takeIf { it > 0.0 }?.let {
            return it
        }

        return null
    }

    fun isPostDeliveryHubScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()
        if (isMarkAsDeliveredScreen(snapshot) || lower.contains("shopped items") || lower.contains("for items not found")) {
            return false
        }
        return isCompletionScreen(lower) ||
            lower.contains("my orders") ||
            lower.contains("available orders") ||
            lower.contains("open metro") ||
            lower.contains("offered orders") ||
            lower.contains("payment history") ||
            lower.contains("no orders")
    }

    private fun isActiveOrderOrDeliveryScreen(lower: String): Boolean {
        return lower.contains("mark as delivered") ||
            lower.contains("shopped items") ||
            lower.contains("for items not found") ||
            lower.contains("contact member") ||
            lower.contains("save a note about this member") ||
            lower.contains("process order") ||
            lower.contains("start shop") ||
            lower.contains("head to store") ||
            lower.contains("deliver order") ||
            lower.contains("review your order")
    }

    override fun parseOffer(snapshot: CapturedScreenSnapshot, parser: OfferParser): ParsedOffer {
        return parser.parse(
            rawText = snapshot.screenText,
            platformHint = DeliveryPlatform.SHIPT,
            explicitAddOnHint = isAddOnScreen(snapshot)
        )
    }
}

class PlatformAdapterRegistry(
    private val adapters: List<PlatformAdapter> = listOf(
        DoorDashAdapter(),
        UberEatsAdapter(),
        ShiptAdapter()
    )
) {
    fun resolveByPackage(packageName: String): PlatformAdapter? =
        adapters.firstOrNull { it.platform.supportsLiveCapture && it.matchesPackage(packageName) }

    fun resolveByPlatform(platform: DeliveryPlatform): PlatformAdapter =
        adapters.first { it.platform == platform }
}
