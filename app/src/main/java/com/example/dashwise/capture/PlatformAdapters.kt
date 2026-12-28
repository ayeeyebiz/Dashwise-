package com.example.dashwise.capture

import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.parser.OfferParser
import com.example.dashwise.parser.ParsedOffer

/**
 * Structured representation of UI controls and text nodes from a platform offer screen.
 * Keeps platform adapters decoupled from Android framework services and 100% unit-testable.
 */
data class CapturedControlNode(
    val controlId: String,
    val label: String,
    val isClickable: Boolean,
    val isEnabled: Boolean
)

data class CapturedScreenSnapshot(
    val packageName: String,
    val screenText: String,
    val controls: List<CapturedControlNode> = emptyList(),
    val isReadableForeground: Boolean = true,
    val isBlankOrError: Boolean = false,
    val capturedAt: Long = System.currentTimeMillis()
) {
    fun findControl(vararg keywords: String): CapturedControlNode? {
        return controls.firstOrNull { node ->
            node.isClickable && node.isEnabled && keywords.any { kw ->
                node.label.contains(kw, ignoreCase = true) ||
                    node.controlId.contains(kw, ignoreCase = true)
            }
        }
    }
}

interface PlatformAdapter {
    val platform: DeliveryPlatform
    val packageName: String
    fun matchesPackage(packageName: String): Boolean = platform.matchesPackage(packageName)
    fun isOfferScreen(snapshot: CapturedScreenSnapshot): Boolean
    fun isAddOnScreen(snapshot: CapturedScreenSnapshot): Boolean
    fun isDeclineConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean
    fun isAcceptedPickupTransition(snapshot: CapturedScreenSnapshot): Boolean
    fun parseOffer(snapshot: CapturedScreenSnapshot, parser: OfferParser): ParsedOffer
}

class DoorDashAdapter : PlatformAdapter {
    override val platform: DeliveryPlatform = DeliveryPlatform.DOORDASH
    override val packageName: String = DeliveryPlatform.DOORDASH.packageName

    override fun isOfferScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()
        if (isDeclineConfirmationDialog(snapshot)) return false
        if (isNonOfferDasherScreen(lower) && snapshot.findControl("accept") == null) return false

        val hasMoney = lower.contains("$")
        val hasMiles = lower.contains(" mi") || lower.contains("mile")
        val hasAcceptControl = snapshot.findControl("accept") != null
        val hasDeclineControl = snapshot.findControl("decline") != null
        val hasOfferCue = hasAcceptControl ||
            hasDeclineControl ||
            lower.contains("accept") ||
            lower.contains("decline") ||
            lower.contains("new order") ||
            lower.contains("add to your route") ||
            lower.contains("on your route") ||
            lower.contains("guaranteed") ||
            lower.contains("incl. tips") ||
            lower.contains("total will be higher") ||
            lower.contains("high paying offer") ||
            lower.contains("deliver by")

        // Allow OCR fallback if Accept + Decline or Accept + mileage are present even when $ isn't in Accessibility text
        return (hasMoney && hasOfferCue) ||
            (hasAcceptControl && (hasDeclineControl || hasMiles)) ||
            (lower.contains("accept") && lower.contains("decline") && hasMiles)
    }

    private fun isNonOfferDasherScreen(lower: String): Boolean {
        return lower.contains("dash ended") ||
            lower.contains("confirm pickup") ||
            lower.contains("arrived at store") ||
            lower.contains("complete delivery steps") ||
            lower.contains("take photo of receipt") ||
            lower.contains("end dash")
    }

    override fun isAddOnScreen(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("add to your route") ||
            lower.contains("on your route") ||
            lower.contains("add-on") ||
            lower.contains("+$")
    }

    override fun isDeclineConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("are you sure you want to decline") ||
            lower.contains("decline this order") ||
            lower.contains("confirm decline") ||
            snapshot.findControl("confirm_decline", "decline order") != null
    }

    override fun isAcceptedPickupTransition(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("directions") ||
            lower.contains("arrived at store") ||
            lower.contains("head to") ||
            lower.contains("pickup by") ||
            lower.contains("start shopping")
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

    override fun isOfferScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()

        val hasActionControl = snapshot.findControl("accept", "match", "tap to accept", "confirm_offer") != null
        if (isNonOfferUberScreen(lower) && !hasActionControl) return false

        val hasMoney = lower.contains("$")
        val hasMiles = lower.contains(" mi") || lower.contains("mile")
        val hasMinutes = lower.contains(" min") || lower.contains("mins")
        val hasOfferCue = hasActionControl ||
            lower.contains("delivery") ||
            lower.contains("exclusive") ||
            lower.contains("trip radar") ||
            lower.contains("match") ||
            lower.contains("accept") ||
            lower.contains("shop & pay") ||
            lower.contains("shop and pay") ||
            lower.contains("package") ||
            lower.contains("includes expected tip") ||
            lower.contains("expected tip") ||
            lower.contains("est. tip") ||
            (hasMiles && hasMinutes)

        // Allow OCR fallback if Uber Driver's Accept / Match button + distance/cue appear even without $ in accessibility nodes
        return (hasMoney && hasOfferCue) ||
            (hasActionControl && (hasMiles || hasMinutes || lower.contains("exclusive") || lower.contains("delivery") || lower.contains("shop & pay")))
    }

    private fun isNonOfferUberScreen(lower: String): Boolean {
        return lower.contains("you're offline") ||
            lower.contains("go online") ||
            lower.contains("finding trips") ||
            lower.contains("cash out") ||
            lower.contains("wallet") ||
            lower.contains("start delivery") ||
            lower.contains("complete delivery") ||
            lower.contains("confirm pickup") ||
            lower.contains("picked up")
    }

    override fun isAddOnScreen(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("+$") ||
            lower.contains("add delivery") ||
            lower.contains("add to route") ||
            lower.contains("additional delivery") ||
            lower.contains("add-on")
    }

    override fun isDeclineConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean = false

    override fun isAcceptedPickupTransition(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("navigate") ||
            lower.contains("pick up") ||
            lower.contains("head to") ||
            lower.contains("start shopping") ||
            lower.contains("confirm pickup")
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

    override fun isOfferScreen(snapshot: CapturedScreenSnapshot): Boolean {
        if (!snapshot.isReadableForeground || snapshot.isBlankOrError) return false
        val lower = snapshot.screenText.lowercase()
        // Never treat active Shipt shopping, review, or drop-off screens as incoming offers
        if (isActiveOrderOrDeliveryScreen(lower) || isCompletionScreen(lower)) {
            return false
        }
        val hasMoney = lower.contains("$")
        val hasOfferCue = snapshot.findControl("claim", "accept") != null ||
            lower.contains("claim") ||
            lower.contains("est. pay") ||
            lower.contains("est pay") ||
            lower.contains("open metro") ||
            lower.contains("available order") ||
            (lower.contains("items") && lower.contains("mi"))
        return hasMoney && hasOfferCue
    }

    override fun isAddOnScreen(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("bundle") || lower.contains("+$")
    }

    override fun isDeclineConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean = false

    override fun isAcceptedPickupTransition(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("start shop") ||
            lower.contains("head to store") ||
            lower.contains("shopping list") ||
            lower.contains("shopped items")
    }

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
        adapters.firstOrNull { it.matchesPackage(packageName) }

    fun resolveByPlatform(platform: DeliveryPlatform): PlatformAdapter =
        adapters.first { it.platform == platform }
}
