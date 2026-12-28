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
        private val SHIPT_PAY_PLUS_TIP_REGEX = Regex(
            """\$\s*(\d{1,4}(?:\.\d{1,2})?)\s*(?:est\.?\s*)?pay\s*(?:plus|\+)\s*\$\s*(\d{1,4}(?:\.\d{1,2})?)\s*(?:est\.?\s*)?tip""",
            RegexOption.IGNORE_CASE
        )
        private val ADDON_PAY_REGEX = Regex("""\+\s*\$\s*(\d{1,4})(?:\.(\d{1,2}))?""")
        private val MILES_REGEX = Regex("""(\+)?\s*(\d{1,3}(?:\.\d{1,2})?)\s*(?:mi|miles|mile)\b""", RegexOption.IGNORE_CASE)
        private val ADDON_MILES_REGEX = Regex("""\+\s*(\d{1,3}(?:\.\d{1,2})?)\s*(?:mi|miles|mile)\b""", RegexOption.IGNORE_CASE)
        private val HOURS_MINUTES_REGEX = Regex(
            """(\d{1,2})\s*(?:hr|hrs|hour|hours)\s*(?:(\d{1,2})\s*(?:min|mins|minute|minutes|m)\b)?""",
            RegexOption.IGNORE_CASE
        )
        private val COMPACT_HOURS_MINUTES_REGEX = Regex("""\b(\d{1,2})h\s*(\d{1,2})m\b""", RegexOption.IGNORE_CASE)
        private val MINUTES_REGEX = Regex(
            """(\+)?\s*(\d{1,3})(?:\s*(?:min|mins|minute|minutes)|m)\b""",
            RegexOption.IGNORE_CASE
        )
        private val SHOPPING_UNIQUE_TOTAL_REGEX = Regex(
            """(\d{1,3})\s*unique(?:\s*items?)?\s*[\s(•,/\-|]+\s*(\d{1,3})\s*(?:total(?:\s*items?)?|units?)""",
            RegexOption.IGNORE_CASE
        )
        private val SHOPPING_ITEMS_UNITS_REGEX = Regex(
            """(\d{1,3})\s*(?:unique\s+|total\s+|est\.?\s+|shopped\s+)?items?\s*(?:[\s(•,/\-|]+\s*(\d{1,3})\s*(?:units?|total(?:\s*items?)?)\s*\)?)?""",
            RegexOption.IGNORE_CASE
        )
        private val SHOPPING_LABEL_FIRST_ITEMS_REGEX = Regex(
            """(?:shopped\s+|total\s+|est\.?\s+|unique\s+)?items?\s*[:(\-\s]\s*(\d{1,3})\b""",
            RegexOption.IGNORE_CASE
        )
        private val SHOPPING_PRODUCTS_REGEX = Regex(
            """(\d{1,3})\s*(?:products?|pcs|qty)\b""",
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
        private val TIME_WINDOW_LINE_REGEX = Regex(
            """^(?:today|tomorrow)?[\s,]*\d{1,2}(?::\d{2})?\s*(?:am|pm)?\s*[–\-]\s*\d{1,2}(?::\d{2})?\s*(?:am|pm)$""",
            RegexOption.IGNORE_CASE
        )
        private val STREET_ADDRESS_REGEX = Regex(
            """^\d{2,6}\s+[A-Za-z0-9.\s]+\b(?:st|street|ave|avenue|rd|road|dr|drive|ln|lane|ct|court|blvd|way|pkwy|pl|cir|trl)\b""",
            RegexOption.IGNORE_CASE
        )
        private val CITY_STATE_ZIP_REGEX = Regex("""^[A-Za-z.\s]+,\s*[A-Z]{2}\s+\d{5}(?:-\d{4})?$""")

        private val SHOPPING_KEYWORDS = listOf(
            "shop & deliver", "shop and deliver", "red card", "shopping",
            "items", "grocery", "target", "safeway", "walgreens", "cvs",
            "aldi", "meijer", "kroger", "shipt", "publix", "wegmans", "h-e-b",
            "costco", "best buy", "petco", "petsmart", "lowe's", "walmart"
        )
        private val RESTAURANT_KEYWORDS = listOf(
            "chipotle", "wingstop", "mcdonald", "chick-fil-a", "panera",
            "taco bell", "wendy", "sweetgreen", "panda express", "sushi",
            "pizza", "burger", "thai", "cafe", "bistro", "kitchen", "grill"
        )
        private val KNOWN_MERCHANT_HINTS = SHOPPING_KEYWORDS + RESTAURANT_KEYWORDS + listOf(
            "starbucks", "dunkin", "subway", "popeyes", "kfc", "five guys",
            "shake shack", "jersey mike", "firehouse", "zaxby", "raising cane",
            "wawa", "sheetz", "7-eleven", "dollar general", "family dollar",
            "total wine", "sephora", "ulta", "office depot", "staples", "whole foods",
            "trader joe", "food lion", "giant", "harris teeter", "sprouts", "lidl"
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

        // 3. Shopping item & unit counts (parsed before duration fallback so items inform shopping time)
        val (itemCount, unitCount) = extractShoppingItemsAndUnits(normalized)
        val hasShoppingKeywords = SHOPPING_KEYWORDS.any { lower.contains(it) }
        val hasRestaurantKeywords = RESTAURANT_KEYWORDS.any { lower.contains(it) }
        val isShopping = platform == DeliveryPlatform.SHIPT || itemCount > 0 || hasShoppingKeywords

        // 4. Duration extraction (accounts for shopping item workload when duration is not explicitly listed)
        val extractedMinutes = extractMinutes(normalized)
        val estimatedMinutes = when {
            extractedMinutes != null && extractedMinutes in 2..240 -> extractedMinutes
            mileageExtraction.miles != null && mileageExtraction.miles > 0.0 -> {
                val driveBase = mileageExtraction.miles * 3.0 + 7.0
                val shoppingAdd = if (isShopping && itemCount > 0) {
                    val extraUnits = (unitCount - itemCount).coerceAtLeast(0)
                    itemCount * 1.25 + extraUnits * 0.35 + 4.0
                } else {
                    0.0
                }
                (driveBase + shoppingAdd).roundToInt().coerceIn(8, 180)
            }
            isShopping && itemCount > 0 -> {
                val extraUnits = (unitCount - itemCount).coerceAtLeast(0)
                (12.0 + itemCount * 1.25 + extraUnits * 0.35).roundToInt().coerceIn(12, 180)
            }
            else -> 20
        }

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
            if (lower.contains("stacked") || lower.contains("batch") || lower.contains("bundle")) 2 else 1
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
            lower.contains("additional tip") ||
            lower.contains("est tip") ||
            lower.contains("est. tip")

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
        // Shipt format: "$8.65 pay plus $0 est tip" or "$12.40 pay + $5.00 est. tip"
        if (!isAddOn) {
            val shiptPay = SHIPT_PAY_PLUS_TIP_REGEX.find(text)
            if (shiptPay != null) {
                val base = shiptPay.groupValues[1].toDoubleOrNull()
                val tip = shiptPay.groupValues[2].toDoubleOrNull() ?: 0.0
                if (base != null && base > 0.0) {
                    return validatePayoutValue(
                        value = base + tip,
                        recoveredDecimal = false,
                        hasTrailingPlus = true
                    )
                }
            }
        }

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

    private fun extractShoppingItemsAndUnits(text: String): Pair<Int, Int> {
        // 1. Shipt "14 unique • 22 total" or "14 unique (22 units)"
        SHOPPING_UNIQUE_TOTAL_REGEX.find(text)?.let { m ->
            val unique = m.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
            val total = m.groupValues.getOrNull(2)?.toIntOrNull() ?: unique
            if (unique > 0) return unique to maxOf(unique, total)
        }

        // 2. Standard "14 items (22 units)", "14 unique items", "14\nitems"
        SHOPPING_ITEMS_UNITS_REGEX.find(text)?.let { m ->
            val items = m.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
            val unitsPair = m.groupValues.getOrNull(2)?.toIntOrNull()
            val unitsOnly = UNITS_ONLY_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (items > 0) {
                val units = maxOf(items, unitsPair ?: unitsOnly ?: items)
                return items to units
            }
        }

        // 3. Label-first formats: "Items: 14", "Items (14)", "Items\n14", "Shopped items 14"
        SHOPPING_LABEL_FIRST_ITEMS_REGEX.find(text)?.let { m ->
            val items = m.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
            val unitsOnly = UNITS_ONLY_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (items > 0) {
                return items to maxOf(items, unitsOnly ?: items)
            }
        }

        // 4. Fallback product/qty count
        SHOPPING_PRODUCTS_REGEX.find(text)?.let { m ->
            val items = m.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
            if (items > 0) return items to items
        }

        // 5. Units-only fallback
        UNITS_ONLY_REGEX.find(text)?.let { m ->
            val units = m.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
            if (units > 0) return units to units
        }

        return 0 to 0
    }

    private fun extractMinutes(text: String): Int? {
        HOURS_MINUTES_REGEX.find(text)?.let { m ->
            val hrs = m.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
            val mins = m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            val total = hrs * 60 + mins
            if (total in 2..240) return total
        }
        COMPACT_HOURS_MINUTES_REGEX.find(text)?.let { m ->
            val hrs = m.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
            val mins = m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
            val total = hrs * 60 + mins
            if (total in 2..240) return total
        }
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

        // Filter out map watermarks, UI chrome, navigation labels, prompts, and addresses
        val ignoredExactOrPrefix = listOf(
            "accept", "decline", "doordash", "uber eats", "shipt", "new order",
            "add to your route", "shop & deliver", "shop and deliver", "guaranteed",
            "incl. tips", "total will be higher", "leave at door", "hand it to me",
            "google map", "google maps", "map", "my location", "zoom in", "zoom out",
            "review your order", "available orders", "open metro", "my orders",
            "offered orders", "claim", "claim order", "claimed", "prepaid",
            "delivery address", "time estimates", "add note", "save a note",
            "shopping details", "for items not found", "contact member", "shopped items",
            "mark as delivered", "start shop", "head to store", "process order",
            "deliver order", "order details", "special requests", "early ok",
            "drop off", "drop-off", "dropoff", "navigate", "back", "close", "done",
            "today", "tomorrow", "est. pay", "estimated pay", "deliver by", "pickup by",
            "delivery window", "items", "unique", "units", "total"
        )

        val candidates = lines.filter { line ->
            val lower = line.lowercase(Locale.US).trim()
            !line.endsWith("?") &&
                !MONEY_REGEX.containsMatchIn(line) &&
                !MILES_REGEX.containsMatchIn(line) &&
                !MINUTES_REGEX.containsMatchIn(line) &&
                !SHOPPING_ITEMS_UNITS_REGEX.containsMatchIn(line) &&
                !SHOPPING_UNIQUE_TOTAL_REGEX.containsMatchIn(line) &&
                !STACK_COUNT_REGEX.containsMatchIn(line) &&
                !TIME_WINDOW_LINE_REGEX.matches(line) &&
                !STREET_ADDRESS_REGEX.containsMatchIn(line) &&
                !CITY_STATE_ZIP_REGEX.matches(line) &&
                !line.all { it.isDigit() || it == ':' || it == '.' || it == '%' || it == ' ' } &&
                ignoredExactOrPrefix.none { tok ->
                    lower == tok || lower.startsWith("$tok ") || lower.startsWith("$tok:") || lower.startsWith("$tok,")
                } &&
                line.length in 2..48
        }

        // Prefer recognized store / restaurant names first (e.g., "Target - Chester", "Chipotle")
        val knownMatch = candidates.firstOrNull { cand ->
            val l = cand.lowercase(Locale.US)
            KNOWN_MERCHANT_HINTS.any { hint -> l.contains(hint) }
        }
        if (knownMatch != null) return listOf(knownMatch)

        // Return single primary merchant candidate to avoid false multi-pickup "1x STACK" flags
        return candidates.take(1)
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
