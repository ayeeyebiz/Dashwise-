package com.example.dashwise.model

enum class DeliveryPlatform(
    val displayName: String,
    val packageName: String,
    val packageNames: Set<String> = setOf(packageName),
    val supportsLiveCapture: Boolean = true,
    val supportsAutoTap: Boolean = true
) {
    DOORDASH(
        displayName = "DoorDash",
        packageName = "com.doordash.driverapp",
        packageNames = setOf("com.doordash.driverapp", "com.dd.driver")
    ),
    UBER_EATS(
        displayName = "Uber Eats",
        packageName = "com.ubercab.driver",
        packageNames = setOf("com.ubercab.driver", "com.ubercab.driver.lite", "com.ubercab.uberlite"),
        supportsLiveCapture = true,
        supportsAutoTap = false
    ),
    SHIPT(
        displayName = "Shipt",
        packageName = "com.shipt.shopper",
        supportsAutoTap = false
    );

    val isRatingOnly: Boolean
        get() = !supportsAutoTap

    fun matchesPackage(pkg: String): Boolean =
        packageNames.any { it.equals(pkg, ignoreCase = true) }

    companion object {
        val ALL_SUPPORTED_PACKAGES: Set<String> = entries.flatMap { it.packageNames }.toSet()
        val ACTIVE_LIVE_PACKAGES: Set<String> = entries
            .filter { it.supportsLiveCapture }
            .flatMap { it.packageNames }
            .toSet()
        fun fromPackage(pkg: String): DeliveryPlatform? = entries.firstOrNull { it.matchesPackage(pkg) }
    }
}

enum class RatingCategory(val label: String, val minScore: Int) {
    EXCELLENT("Excellent", 90),
    VERY_GOOD("Very good", 80),
    GOOD("Good", 70),
    MARGINAL("Marginal", 55),
    POOR("Poor", 40),
    REJECT("Reject", 0);

    companion object {
        fun fromScore(score: Int): RatingCategory = when {
            score >= 90 -> EXCELLENT
            score >= 80 -> VERY_GOOD
            score >= 70 -> GOOD
            score >= 55 -> MARGINAL
            score >= 40 -> POOR
            else -> REJECT
        }
    }
}

enum class OfferStatus(val label: String) {
    OFFER_RECEIVED("Offer received"),
    OFFER_VERIFIED("Offer verified"),
    ACCEPTED("Accepted"),
    DECLINED("Declined"),
    TRAVELING_TO_MERCHANT("Traveling to merchant"),
    ARRIVED_AT_MERCHANT("Arrived at merchant"),
    PICKUP_VERIFICATION("Pickup verification"),
    PICKUP_COMPLETED("Pickup completed"),
    TRAVELING_TO_CUSTOMER("Traveling to customer"),
    ARRIVED_AT_CUSTOMER("Arrived at customer"),
    DROPOFF_VERIFICATION("Drop-off verification"),
    COMPLETED("Completed"),
    EARNINGS_RECONCILED("Earnings reconciled"),
    CANCELED("Canceled"),
    OUTCOME_UNKNOWN("Outcome unknown"),
    NEEDS_REVIEW("Needs review");

    fun isActiveDelivery(): Boolean = this in setOf(
        ACCEPTED,
        TRAVELING_TO_MERCHANT,
        ARRIVED_AT_MERCHANT,
        PICKUP_VERIFICATION,
        PICKUP_COMPLETED,
        TRAVELING_TO_CUSTOMER,
        ARRIVED_AT_CUSTOMER,
        DROPOFF_VERIFICATION
    )

    fun isCompletedOrReconciled(): Boolean = this == COMPLETED || this == EARNINGS_RECONCILED
}

enum class StopStatus(val label: String) {
    PENDING("Pending"),
    IN_PROGRESS("In progress"),
    DELIVERED("Delivered"),
    CANCELED("Canceled"),
    NEEDS_REVIEW("Needs review");

    fun isTerminal(): Boolean = this == DELIVERED || this == CANCELED
}

enum class DeliveryWorkflowType(val label: String) {
    STANDARD("Standard delivery"),
    PHOTO_DELIVERY("Leave at door (Photo)"),
    HANDOFF_DELIVERY("Hand to customer"),
    PIN_DELIVERY("Customer PIN required"),
    SIGNATURE_DELIVERY("Signature / ID required"),
    SHOPPING_CHECKOUT("Shop & Deliver")
}

enum class AutomationMode(val label: String) {
    MONITORING_ONLY("Monitoring only"),
    AUTO_ACCEPT("Auto accept enabled"),
    AUTO_DECLINE("Auto decline enabled"),
    FULL_AUTOMATION("Full automation"),
    PAUSED("Paused")
}

enum class OrderRequirement(val label: String) {
    PHOTO_REQUIRED("Drop-off photo"),
    PIN_REQUIRED("Customer PIN"),
    SIGNATURE_REQUIRED("Signature"),
    ID_VERIFICATION("ID / Age check"),
    RED_CARD("Red Card / Checkout"),
    CATERING_BAG("Catering bag"),
    PIZZA_BAG("Pizza bag"),
    HEAVY_ITEM("Heavy item")
}

enum class HistorySortOption(val label: String) {
    MOST_RECENT("Most recent"),
    HIGHEST_PAYOUT("Highest payout"),
    HIGHEST_RATING("Highest rating"),
    HIGHEST_HOURLY("Highest hourly"),
    HIGHEST_PER_MILE("Highest $/mi")
}

enum class ReportDateRange(val label: String) {
    TODAY("Today"),
    YESTERDAY("Yesterday"),
    THIS_WEEK("This Week"),
    LAST_WEEK("Last Week"),
    THIS_MONTH("This Month"),
    LAST_MONTH("Last Month"),
    THIS_YEAR("This Year"),
    CUSTOM("Custom Range")
}

enum class AutomationDecisionAction {
    NONE,
    AUTO_ACCEPT,
    AUTO_DECLINE,
    HOLD_FOR_VERIFICATION
}

data class BlockedMerchant(
    val name: String,
    val autoDecline: Boolean = true
) {
    fun matches(candidate: String): Boolean {
        val needle = normalizeMerchantKey(name)
        val haystack = normalizeMerchantKey(candidate)
        if (needle.isEmpty() || haystack.isEmpty()) return false
        if (haystack == needle) return true
        return if (needle.length >= 3) {
            haystack.contains(needle)
        } else {
            haystack.split(' ').any { it == needle }
        }
    }

    companion object {
        fun normalizeMerchantKey(raw: String): String {
            return raw.lowercase(java.util.Locale.US)
                .replace(Regex("""\(\s*#?\d+\s*\)"""), " ")
                .replace(Regex("""[^a-z0-9']+"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
        }
    }
}

data class DashWiseSettings(
    val automationMode: AutomationMode = AutomationMode.MONITORING_ONLY,
    val isPaused: Boolean = false,
    val autoDeclineConfirmation: Boolean = true,
    val autoAcceptanceVerification: Boolean = true,
    val deliveryCompletionTracking: Boolean = true,
    val addOnRecognition: Boolean = true,
    val offerSoundsEnabled: Boolean = true,
    val warningSoundsEnabled: Boolean = true,
    val soundVolume: Float = 0.8f,
    val diagnosticRecordingEnabled: Boolean = true,
    val daiObservationEnabled: Boolean = true,
    val daiAdaptiveRatingEnabled: Boolean = false,
    val daiPredictiveInsightsEnabled: Boolean = true,
    val dailyEarningsGoal: Double = 200.0,
    val weeklyEarningsGoal: Double = 1000.0,
    val autoPauseDoorDashOnUber: Boolean = false,
    val autoStopUberOnDoorDash: Boolean = false,
    val autoResumeOtherAppAfterDelivery: Boolean = false,
    val multiAppRemindersEnabled: Boolean = true,
    val blockedMerchants: List<BlockedMerchant> = emptyList()
) {
    val effectiveAutomationMode: AutomationMode
        get() = if (isPaused) AutomationMode.PAUSED else automationMode

    fun findBlockedMatch(merchantName: String, stopMerchants: List<String> = emptyList()): BlockedMerchant? {
        if (blockedMerchants.isEmpty()) return null
        val candidates = (listOf(merchantName) + stopMerchants)
            .filter { it.isNotBlank() && !it.equals("Unknown Merchant", ignoreCase = true) }
        return blockedMerchants.firstOrNull { rule ->
            candidates.any { candidate -> rule.matches(candidate) }
        }
    }
}
