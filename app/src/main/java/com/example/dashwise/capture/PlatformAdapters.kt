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
    fun matchesPackage(packageName: String): Boolean = packageName.equals(this.packageName, ignoreCase = true)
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
        val hasMoney = lower.contains("$")
        val hasAcceptOrDecline = snapshot.findControl("accept") != null ||
            snapshot.findControl("decline") != null ||
            lower.contains("accept") ||
            lower.contains("new order") ||
            lower.contains("add to your route")
        return hasMoney && hasAcceptOrDecline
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
        return lower.contains("$") && (lower.contains("delivery") || lower.contains("exclusive") || lower.contains("accept"))
    }

    override fun isAddOnScreen(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("+$") || lower.contains("add delivery")
    }

    override fun isDeclineConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean = false

    override fun isAcceptedPickupTransition(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("navigate") || lower.contains("pick up")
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
        return lower.contains("$") && (lower.contains("claim") || lower.contains("items") || lower.contains("shipt"))
    }

    override fun isAddOnScreen(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("bundle") || lower.contains("+$")
    }

    override fun isDeclineConfirmationDialog(snapshot: CapturedScreenSnapshot): Boolean = false

    override fun isAcceptedPickupTransition(snapshot: CapturedScreenSnapshot): Boolean {
        val lower = snapshot.screenText.lowercase()
        return lower.contains("start shop") || lower.contains("shopping list")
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
