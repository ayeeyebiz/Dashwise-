package com.example.dashwise.parser

import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.DeliveryWorkflowType
import com.example.dashwise.model.OrderRequirement
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.roundToInt

data class ParsedOffer(
    val platform: DeliveryPlatform,
    val merchantName: String,
    val merchantLocationId: String,
    val offeredPayout: Double?,
    val listedMileage: Double?,
    val estimatedMinutes: Int,
    val pickupCount: Int,
    val dropoffCount: Int,
    val isShopping: Boolean,
    val shoppingItemCount: Int,
    val shoppingUnitCount: Int,
    val isStacked: Boolean,
    val isAddOn: Boolean,
    val isMixedStack: Boolean,
    val workflowType: DeliveryWorkflowType,
    val requirements: Set<OrderRequirement>,
    val potentialAdditionalTip: Boolean,
    val stopMerchants: List<String>,
    val customerLabels: List<String>,
    val recoveredOcrDecimal: Boolean,
    val payoutHoldReason: String?,
    val mileageHoldReason: String?,
    val missingFields: List<String>,
    val fingerprint: String
) {
    val isEconomicsValid: Boolean
        get() = offeredPayout != null &&
            offeredPayout > 0.0 &&
            listedMileage != null &&
            listedMileage > 0.0 &&
            payoutHoldReason == null &&
            mileageHoldReason == null
}

/**
 * Deterministic multi-platform offer parser for DoorDash (primary), Uber Eats, and Shipt.
 * Never invents missing payout or mileage values — places explicit verification holds instead.
 */
class OfferParser {

    companion object {
        private val MONEY_REGEX = Regex("""(\+)?\$\s*(\d{1,4})(?:\.(\d{1,2}))?(\+)?""")
        private val ADDON_PAY_REGEX = Regex("""\+\s*\$\s*(\d{1,4})(?:\.(\d{1,2}))?""")
        private val MILES_REGEX = Regex("""(\+)?\s*(\d{1,3}(?:\.\d{1,2})?)\s*(?:mi|miles|mile)\b""", RegexOption.IGNORE_CASE)
        private val ADDON_MILES_REGEX = Regex("""\+\s*(\d{1,3}(?:\.\d{1,2})?)\s*(?:mi|miles|mile)\b""", RegexOption.IGNORE_CASE)
        private val MINUTES_REGEX = Regex("""(\+)?\s*(\d{1,3})\s*(?:min|mins|minutes)\b""", RegexOption.IGNORE_CASE)
        private val SHOPPING_ITEMS_UNITS_REGEX = Regex(
            """(\d{1,3})\s*items?\s*(?:\(\s*(\d{1,3})\s*units?\s*\)|/\s*(\d{1,3})\s*units?)?""",
            RegexOption.IGNORE_CASE
        )
        private val UNITS_ONLY_REGEX = Regex("""(\d{1,3})\s*units?\b""", RegexOption.IGNORE_CASE)
        private val STACK_COUNT_REGEX = Regex(
            """(\d)\s*(?:orders?|deliveries|stops?|customers?)\b""",
            RegexOption.IGNORE_CASE
        )
        private val PICKUP_COUNT_REGEX = Regex("""(\d)\s*pickups?\b""", RegexOption.IGNORE_CASE)
        private val MERCHANT_EXPLICIT_REGEX = Regex(
            """(?:Merchant|Store|Pickup|From)\s*[:\-]\s*(.+)""",
            RegexOption.IGNORE_CASE
        )
        private val CUSTOMER_LABEL_REGEX = Regex(
            """(?:Drop-?off|Customer|Deliver to)\s*#?\d*\s*[:\-]\s*(.+)""",
            RegexOption.IGNORE_CASE
        )

        private val SHOPPING_KEYWORDS = listOf(
            "shop & deliver", "shop and deliver", "red card", "shopping",
            "items", "grocery", "target", "safeway", "walgreens", "cvs",
            "aldi", "meijer", "kroger", "shipt"
        )
        private val RESTAURANT_KEYWORDS = listOf(
            "chipotle", "wingstop", "mcdonald", "chick-fil-a", "panera",
            "taco bell", "wendy", "sweetgreen", "panda express", "sushi",
            "pizza", "burger", "thai", "cafe", "bistro", "kitchen", "grill"
        )
    }

    fun parse(
        rawText: String,
        platformHint: DeliveryPlatform = DeliveryPlatform.DOORDASH,
        explicitAddOnHint: Boolean = false
    ): ParsedOffer {
        val cleanedLines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val normalized = cleanedLines.joinToString("\n")
        val lower = normalized.lowercase(Locale.US)

        val platform = detectPlatform(lower, platformHint)
        val isAddOn = explicitAddOnHint ||
            lower.contains("add to your route") ||
            lower.contains("add-on") ||
            lower.contains("on your route") ||
            ADDON_PAY_REGEX.containsMatchIn(normalized) ||
            ADDON_MILES_REGEX.containsMatchIn(normalized)

        // 1. Payout extraction + Missing Decimal Recovery (never invents if absent)
        val payoutExtraction = extractPayout(normalized, isAddOn)

        // 2. Mileage extraction + Incorrect OCR Mileage sanity validation (never invents if absent)
        val mileageExtraction = extractMileage(normalized, isAddOn)

        // 3. Duration extraction (estimate from mileage only when mileage is valid & duration absent)
        val extractedMinutes = extractMinutes(normalized)
        val estimatedMinutes = when {
            extractedMinutes != null && extractedMinutes in 2..240 -> extractedMinutes
            mileageExtraction.miles != null && mileageExtraction.miles > 0.0 -> {
                val base = (mileageExtraction.miles * 3.0 + 7.0).roundToInt()
                base.coerceIn(8, 120)
            }
            else -> 20
        }

        // 4. Shopping item & unit counts
        val itemMatch = SHOPPING_ITEMS_UNITS_REGEX.find(normalized)
        val itemCount = itemMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val unitFromPair = itemMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
            ?: itemMatch?.groupValues?.getOrNull(3)?.toIntOrNull()
        val unitOnly = UNITS_ONLY_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val unitCount = unitFromPair ?: unitOnly ?: itemCount

        val hasShoppingKeywords = SHOPPING_KEYWORDS.any { lower.contains(it) }
        val hasRestaurantKeywords = RESTAURANT_KEYWORDS.any { lower.contains(it) }
        val isShopping = platform == DeliveryPlatform.SHIPT || itemCount > 0 || hasShoppingKeywords

        // 5. Merchant names & stacked detection
        val extractedMerchants = extractMerchants(cleanedLines)
        val primaryMerchant = extractedMerchants.firstOrNull() ?: "Unknown Merchant"
        val merchantLocationId = buildMerchantLocationId(platform, primaryMerchant)

        val stackMatch = STACK_COUNT_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val explicitCustomers = extractCustomerLabels(cleanedLines)
        val inferredDropoffs = maxOf(
            1,
            stackMatch ?: 1,
            explicitCustomers.size,
            if (lower.contains("stacked") || lower.contains("batch")) 2 else 1
        )
        val explicitPickups = PICKUP_COUNT_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val pickupCount = maxOf(
            1,
            explicitPickups ?: extractedMerchants.distinct().size
        ).coerceAtMost(inferredDropoffs.coerceAtLeast(extractedMerchants.size))

        val isStacked = !isAddOn && (inferredDropoffs > 1 || pickupCount > 1)
        val isMixedStack = isStacked && hasShoppingKeywords && hasRestaurantKeywords

        // Ensure every drop-off has a safe anonymous label (never leaves missing drop-off labels)
        val finalCustomerLabels = (1..inferredDropoffs).map { idx ->
            "Customer $idx"
        }

        // 6. Requirements & workflow type
        val requirements = mutableSetOf<OrderRequirement>()
        if (lower.contains("pin") && (lower.contains("required") || lower.contains("enter pin") || lower.contains("customer pin"))) {
            requirements.add(OrderRequirement.PIN_REQUIRED)
        }
        if (lower.contains("signature")) {
            requirements.add(OrderRequirement.SIGNATURE_REQUIRED)
        }
        if (lower.contains("id check") || lower.contains("alcohol") || lower.contains("age verification")) {
            requirements.add(OrderRequirement.ID_VERIFICATION)
        }
        if (lower.contains("leave at door") || lower.contains("photo")) {
            requirements.add(OrderRequirement.PHOTO_REQUIRED)
        }
        if (lower.contains("red card") || isShopping) {
            requirements.add(OrderRequirement.RED_CARD)
        }
        if (lower.contains("pizza bag")) {
            requirements.add(OrderRequirement.PIZZA_BAG)
        }
        if (lower.contains("catering")) {
            requirements.add(OrderRequirement.CATERING_BAG)
        }

        val workflowType = when {
            OrderRequirement.PIN_REQUIRED in requirements -> DeliveryWorkflowType.PIN_DELIVERY
            OrderRequirement.SIGNATURE_REQUIRED in requirements ||
                OrderRequirement.ID_VERIFICATION in requirements -> DeliveryWorkflowType.SIGNATURE_DELIVERY
            isShopping -> DeliveryWorkflowType.SHOPPING_CHECKOUT
            lower.contains("hand it to me") || lower.contains("hand to customer") || lower.contains("handoff") ->
                DeliveryWorkflowType.HANDOFF_DELIVERY
            OrderRequirement.PHOTO_REQUIRED in requirements -> DeliveryWorkflowType.PHOTO_DELIVERY
            else -> DeliveryWorkflowType.STANDARD
        }

        val potentialAdditionalTip = payoutExtraction.hasPlusIndicator ||
            lower.contains("total will be higher") ||
            lower.contains("incl. tips") ||
            lower.contains("hidden tip") ||
            lower.contains("additional tip")

        val missingFields = mutableListOf<String>()
        if (payoutExtraction.payout == null) missingFields.add("payout")
        if (mileageExtraction.miles == null) missingFields.add("mileage")
        if (primaryMerchant == "Unknown Merchant") missingFields.add("merchant")

        val fingerprint = computeFingerprint(
            platform = platform,
            merchant = primaryMerchant,
            payout = payoutExtraction.payout,
            mileage = mileageExtraction.miles,
            dropoffs = inferredDropoffs,
            isAddOn = isAddOn
        )

        return ParsedOffer(
            platform = platform,
            merchantName = primaryMerchant,
            merchantLocationId = merchantLocationId,
            offeredPayout = payoutExtraction.payout,
            listedMileage = mileageExtraction.miles,
            estimatedMinutes = estimatedMinutes,
            pickupCount = pickupCount,
            dropoffCount = inferredDropoffs,
            isShopping = isShopping,
            shoppingItemCount = itemCount,
            shoppingUnitCount = unitCount,
            isStacked = isStacked,
            isAddOn = isAddOn,
            isMixedStack = isMixedStack,
            workflowType = workflowType,
            requirements = requirements,
            potentialAdditionalTip = potentialAdditionalTip,
            stopMerchants = if (extractedMerchants.isEmpty()) listOf(primaryMerchant) else extractedMerchants,
            customerLabels = finalCustomerLabels,
            recoveredOcrDecimal = payoutExtraction.recoveredDecimal,
            payoutHoldReason = payoutExtraction.holdReason,
            mileageHoldReason = mileageExtraction.holdReason,
            missingFields = missingFields,
            fingerprint = fingerprint
        )
    }

    private fun detectPlatform(lower: String, hint: DeliveryPlatform): DeliveryPlatform = when {
        lower.contains("ubereats") || lower.contains("uber eats") -> DeliveryPlatform.UBER_EATS
        lower.contains("shipt") -> DeliveryPlatform.SHIPT
        lower.contains("doordash") || lower.contains("dasher") -> DeliveryPlatform.DOORDASH
        else -> hint
    }

    private data class PayoutParseResult(
        val payout: Double?,
        val recoveredDecimal: Boolean,
        val hasPlusIndicator: Boolean,
        val holdReason: String?
    )

    private fun extractPayout(text: String, isAddOn: Boolean): PayoutParseResult {
        val matches = MONEY_REGEX.findAll(text).toList()
        if (matches.isEmpty()) {
            return PayoutParseResult(
                payout = null,
                recoveredDecimal = false,
                hasPlusIndicator = false,
                holdReason = "Payout missing from capture"
            )
        }

        // Prefer "+$X.XX" match if add-on
        val chosen = if (isAddOn) {
            matches.firstOrNull { it.groupValues[1] == "+" } ?: matches.first()
        } else {
            matches.first()
        }

        val wholePart = chosen.groupValues[2]
        val centsPart = chosen.groupValues[3]
        val hasTrailingPlus = chosen.groupValues[4] == "+"

        if (centsPart.isNotEmpty()) {
            val normalizedCents = if (centsPart.length == 1) "${centsPart}0" else centsPart
            val value = "$wholePart.$normalizedCents".toDoubleOrNull()
            return validatePayoutValue(value, recoveredDecimal = false, hasTrailingPlus = hasTrailingPlus)
        }

        // Missing decimal recovery heuristic:
        // e.g., OCR reads "$1250" instead of "$12.50" or "$875" instead of "$8.75"
        val rawInt = wholePart.toIntOrNull()
        if (rawInt != null && wholePart.length in 3..4 && rawInt >= 250) {
            val recovered = rawInt / 100.0
            if (recovered in 2.50..99.99) {
                return PayoutParseResult(
                    payout = recovered,
                    recoveredDecimal = true,
                    hasPlusIndicator = hasTrailingPlus,
                    holdReason = null
                )
            }
        }

        return validatePayoutValue(
            rawInt?.toDouble(),
            recoveredDecimal = false,
            hasTrailingPlus = hasTrailingPlus
        )
    }

    private fun validatePayoutValue(
        value: Double?,
        recoveredDecimal: Boolean,
        hasTrailingPlus: Boolean
    ): PayoutParseResult {
        return when {
            value == null || value <= 0.0 -> PayoutParseResult(
                payout = null,
                recoveredDecimal = false,
                hasPlusIndicator = hasTrailingPlus,
                holdReason = "Invalid payout amount"
            )
            value > 350.0 -> PayoutParseResult(
                payout = null,
                recoveredDecimal = false,
                hasPlusIndicator = hasTrailingPlus,
                holdReason = "Payout $value exceeds sanity limit — verification hold"
            )
            else -> PayoutParseResult(
                payout = value,
                recoveredDecimal = recoveredDecimal,
                hasPlusIndicator = hasTrailingPlus,
                holdReason = null
            )
        }
    }

    private data class MileageParseResult(
        val miles: Double?,
        val holdReason: String?
    )

    private fun extractMileage(text: String, isAddOn: Boolean): MileageParseResult {
        val matches = MILES_REGEX.findAll(text).toList()
        if (matches.isEmpty()) {
            return MileageParseResult(
                miles = null,
                holdReason = "Mileage missing from capture"
            )
        }
        val chosen = if (isAddOn) {
            matches.firstOrNull { it.groupValues[1] == "+" } ?: matches.first()
        } else {
            matches.first()
        }
        val rawMiles = chosen.groupValues[2].toDoubleOrNull()
        return when {
            rawMiles == null || rawMiles <= 0.0 -> MileageParseResult(
                miles = null,
                holdReason = "Mileage cannot be zero or unreadable"
            )
            rawMiles > 85.0 -> MileageParseResult(
                miles = null,
                holdReason = "OCR mileage (${rawMiles} mi) failed sanity check — verification hold"
            )
            else -> MileageParseResult(miles = rawMiles, holdReason = null)
        }
    }

    private fun extractMinutes(text: String): Int? {
        return MINUTES_REGEX.find(text)?.groupValues?.getOrNull(2)?.toIntOrNull()
    }

    private fun extractMerchants(lines: List<String>): List<String> {
        val explicit = mutableListOf<String>()
        for (line in lines) {
            val match = MERCHANT_EXPLICIT_REGEX.find(line)
            if (match != null) {
                val raw = match.groupValues[1].trim()
                raw.split("+", "&", " / ").map { it.trim() }.filter { it.length >= 2 }.forEach {
                    if (it.lowercase(Locale.US) !in setOf("deliver", "shop")) {
                        explicit.add(it)
                    }
                }
            }
        }
        if (explicit.isNotEmpty()) return explicit.distinct()

        // Fallback: first non-numeric, non-button, non-metadata line
        val ignoredTokens = setOf(
            "accept", "decline", "doordash", "uber eats", "shipt", "new order",
            "add to your route", "shop & deliver", "shop and deliver", "guaranteed",
            "incl. tips", "total will be higher", "leave at door", "hand it to me"
        )
        val candidates = lines.filter { line ->
            val lower = line.lowercase(Locale.US)
            !MONEY_REGEX.containsMatchIn(line) &&
                !MILES_REGEX.containsMatchIn(line) &&
                !MINUTES_REGEX.containsMatchIn(line) &&
                !SHOPPING_ITEMS_UNITS_REGEX.containsMatchIn(line) &&
                !STACK_COUNT_REGEX.containsMatchIn(line) &&
                ignoredTokens.none { lower == it || lower.startsWith("deliver by") || lower.startsWith("pickup by") } &&
                line.length in 2..48
        }
        return candidates.take(2)
    }

    private fun extractCustomerLabels(lines: List<String>): List<String> {
        return lines.mapNotNull { line ->
            CUSTOMER_LABEL_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim()
        }
    }

    private fun buildMerchantLocationId(platform: DeliveryPlatform, merchant: String): String {
        val slug = merchant.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .ifEmpty { "unknown" }
        return "${platform.name.lowercase(Locale.US)}_$slug"
    }

    private fun computeFingerprint(
        platform: DeliveryPlatform,
        merchant: String,
        payout: Double?,
        mileage: Double?,
        dropoffs: Int,
        isAddOn: Boolean
    ): String {
        val raw = "${platform.name}|${merchant.lowercase(Locale.US)}|${payout?.let { String.format(Locale.US, "%.2f", it) } ?: "NA"}|" +
            "${mileage?.let { String.format(Locale.US, "%.1f", it) } ?: "NA"}|$dropoffs|$isAddOn"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }
}
