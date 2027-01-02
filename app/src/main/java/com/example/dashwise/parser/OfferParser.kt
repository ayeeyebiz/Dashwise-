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
    val fingerprint: String,
    val isHeavyItem: Boolean = false,
    val hasExplicitDuration: Boolean = true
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
            """\$\s*(\d{1,4}(?:\.\d{1,2})?)\s*(?:(?:est\.?\s*)?pay\s*)?(?:plus|\+)\s*\$\s*(\d{1,4}(?:\.\d{1,2})?)\s*(?:est\.?\s*)?tip""",
            RegexOption.IGNORE_CASE
        )
        private val ADDON_PAY_REGEX = Regex("""\+\s*\$\s*(\d{1,4})(?:\.(\d{1,2}))?""")
        private val MILES_REGEX = Regex("""(\+)?\s*(\d{1,3}(?:[.,]\d{1,2})?)\s*(?:mi|miles|mile)\b""", RegexOption.IGNORE_CASE)
        private val ADDON_MILES_REGEX = Regex("""(?:\+|additional\s+|extra\s+|adds\s+)\s*(\d{1,3}(?:[.,]\d{1,2})?)\s*(?:mi|miles|mile)\b""", RegexOption.IGNORE_CASE)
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
            """\b(\d)\s*(?:orders?|deliveries|drop-?offs?|customers?)\b""",
            RegexOption.IGNORE_CASE
        )
        private val STOPS_COUNT_REGEX = Regex(
            """\b(\d)\s*stops?\b""",
            RegexOption.IGNORE_CASE
        )
        private val UBER_PAREN_STACK_REGEX = Regex(
            """(?:delivery|deliveries|shop\s*(?:&|and)\s*(?:pay|deliver)|package|connect|courier)\s*\(\s*(\d)\s*\)""",
            RegexOption.IGNORE_CASE
        )
        private val UBER_TIME_MILE_PAIR_REGEX = Regex(
            """(\d{1,3})\s*(?:min|mins|minute|minutes)\s*\(\s*(\d{1,3}(?:\.\d{1,2})?)\s*(?:mi|miles|mile)\s*\)""",
            RegexOption.IGNORE_CASE
        )
        private val PICKUP_COUNT_REGEX = Regex("""\b(\d)\s*pickups?\b""", RegexOption.IGNORE_CASE)
        private val TOTAL_MILES_REGEX = Regex(
            """(?:total\D{0,10})?(\d{1,3}(?:\.\d{1,2})?)\s*(?:mi|miles|mile)\b(?:\)?\s*total)""",
            RegexOption.IGNORE_CASE
        )
        private val TOTAL_MINUTES_REGEX = Regex(
            """(\d{1,3})\s*(?:min|mins|minute|minutes)\s*(?:\([^)]*\)\s*)?total\b""",
            RegexOption.IGNORE_CASE
        )
        private val HOURLY_RATE_SUFFIX_REGEX = Regex("""^\s*/\s*(?:hr|hour)\b""", RegexOption.IGNORE_CASE)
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
            """^\d{2,6}\s+[A-Za-z0-9.\s]+\b(?:st|street|ave|avenue|rd|road|dr|drive|ln|lane|ct|court|blvd|way|pkwy|pl|cir|trl|hwy|highway|rte|route|tpke|turnpike|pike|expy|loop|sq|ter|terrace|plz|plaza|ste|suite)\b""",
            RegexOption.IGNORE_CASE
        )
        private val MAP_ROAD_LABEL_REGEX = Regex(
            """^(?:(?:[NSEW]\.?\s+)?[A-Za-z0-9.'\s]{1,28}\b(?:rd|road|dr|drive|ln|lane|ct|court|st|street|ave|avenue|blvd|way|pkwy|pl|cir|trl|hwy|highway|expy|loop|pike|turnpike|tpke|ter|terrace)|(?:route|rte|us|va|sr|i)\s*[-#]?\s*\d{1,4})$""",
            RegexOption.IGNORE_CASE
        )
        private val CROSS_STREET_REGEX = Regex(
            """\b(?:st|street|ave|avenue|rd|road|dr|drive|ln|lane|ct|court|blvd|way|pkwy|pl|cir|trl|hwy|highway|rte|route|tpke|turnpike|pike|expy|loop|ter|terrace)\b[^,\n]{0,6}\s*(?:&|and|/)\s*[A-Za-z0-9.\s]{2,}""",
            RegexOption.IGNORE_CASE
        )
        private val CITY_STATE_ZIP_REGEX = Regex("""^[A-Za-z.\s]+,\s*[A-Z]{2}\s+\d{5}(?:-\d{4})?$""")
        private val CITY_STATE_NO_ZIP_REGEX = Regex("""^[A-Za-z.\s]{2,32},\s*[A-Z]{2}$""")
        private val GENERIC_CUSTOMER_DROPOFF_REGEX = Regex(
            """^(?:customer\s+drop-?off|customer\s+drop\s+off|drop-?off\s*#?\d*)$""",
            RegexOption.IGNORE_CASE
        )

        // Explicit shopping workflow phrases (NOTE: "red card" is NOT a shopping phrase — fast-food
        // restaurants like Raising Cane's require Red Card payment at the counter without grocery shopping!)
        private val SHOPPING_EXPLICIT_PHRASES = listOf(
            "shop & deliver", "shop and deliver", "shop & pay", "shop and pay",
            "shopping", "grocery"
        )
        private val SHOPPING_MERCHANT_BRANDS = listOf(
            "target", "safeway", "walgreens", "cvs", "aldi", "meijer", "kroger",
            "shipt", "publix", "wegmans", "h-e-b", "costco", "best buy",
            "petco", "petsmart", "lowe's", "walmart", "dollar general",
            "family dollar", "total wine", "sephora", "ulta", "office depot",
            "staples", "whole foods", "trader joe", "food lion", "giant",
            "harris teeter", "sprouts", "lidl"
        )
        private val RESTAURANT_KEYWORDS = listOf(
            "chipotle", "wingstop", "mcdonald", "chick-fil-a", "panera",
            "taco bell", "wendy", "sweetgreen", "panda express", "raising cane",
            "starbucks", "dunkin", "subway", "popeyes", "kfc", "five guys",
            "shake shack", "jersey mike", "firehouse", "zaxby", "crumbl",
            "chilis", "chili's", "applebee", "outback", "olive garden",
            "red lobster", "buffalo wild", "denny", "ihop", "waffle house",
            "sonic", "drive-in", "drive in", "burger king", "arby", "hardee",
            "carl's jr", "jack in the box", "whataburger", "culver", "bojangles",
            "cook out", "checkers", "rally's", "dairy queen", "little caesars",
            "domino", "papa john", "papa murphy", "pizza hut", "marco's",
            "jimmy john", "potbelly", "qdoba", "moe's", "tropical smoothie",
            "smoothie king", "cava", "cracker barrel", "bob evans", "texas roadhouse",
            "longhorn", "cheesecake factory", "p.f. chang", "benihana", "ruby tuesday",
            "tgi fridays", "dave's hot", "el pollo", "del taco", "church's",
            "krystal", "white castle", "tim hortons", "krispy kreme", "auntie anne",
            "cinnabon", "cold stone", "baskin", "dutch bros", "caribou", "insomnia cookies",
            "top's china", "sushi", "pizza", "burger", "thai", "cafe",
            "bistro", "kitchen", "grill", "chicken", "taco", "bbq",
            "noodle", "ramen", "bakery", "deli", "donut", "coffee", "china",
            "cuisine", "indian", "mexican", "italian", "japanese", "chinese",
            "korean", "vietnamese", "pho", "teriyaki", "hibachi", "steakhouse",
            "seafood", "diner", "tavern", "cantina", "taqueria", "pizzeria",
            "wings", "sandwich", "bagel", "creamery", "smoothie", "boba",
            "curry", "shawarma", "kebab", "gyro", "wok", "palace", "buffet"
        )
        // Strictly store/restaurant brand names — NEVER generic UI badges like "Red Card" or "Shop & Deliver"
        private val KNOWN_MERCHANT_HINTS = SHOPPING_MERCHANT_BRANDS + RESTAURANT_KEYWORDS + listOf(
            "wawa", "sheetz", "7-eleven"
        )

        private val CUSTOMER_INITIAL_NAME_REGEX = Regex(
            """^[A-Za-z][A-Za-z'\-]{1,18}\s+[A-Za-z]\.?$"""
        )

        private val ROUTE_PICKUP_TIME_LINE_REGEX = Regex(
            """^(?:pickup|pick\s*up|shop(?:\s*(?:&|and)\s*deliver)?)\s*[•\-]\s*\d{1,2}:\d{2}\s*(?:am|pm)\b""",
            RegexOption.IGNORE_CASE
        )

        private val ROUTE_DROPOFF_TIME_LINE_REGEX = Regex(
            """^drop[\s\-]?off\s*[•\-]\s*\d{1,2}:\d{2}\s*(?:am|pm)\b""",
            RegexOption.IGNORE_CASE
        )

        // Food items, condiments, and DoorDash pickup-checklist labels that must NEVER be mistaken for merchants
        private val MENU_ITEM_MODIFIER_WORDS = listOf(
            "sauce", "packet", "packets", "dip", "dipping", "dressing", "salsa", "crema",
            "aioli", "glaze", "seasoning", "quesadilla", "burrito", "nachos", "fries",
            "french fries", "drink", "dessert", "frequently missed", "no ice", "side of",
            "combo", "crunchwrap", "chalupa", "gordita", "baja blast", "soft drink",
            "fountain", "utensils", "napkins", "straw", "extra cheese", "sour cream",
            "guacamole", "ranch", "mayo", "ketchup", "mustard", "hot sauce", "mild sauce",
            "fire sauce", "diablo sauce", "soft taco", "crunchy taco", "chicken nuggets",
            "mcflurry", "hash brown", "milkshake", "lemonade", "iced tea", "sweet tea"
        )

        // Accessibility contentDescriptions & platform UI chrome that must NEVER be mistaken for a merchant name
        private val UI_CHROME_LABELS = listOf(
            "side menu", "open menu", "close menu", "main menu", "navigation menu", "navigation drawer",
            "open navigation drawer", "menu", "help", "help menu", "support", "dash preferences",
            "preferences", "settings", "safety", "safety toolkit", "safety shield", "safedash", "adt",
            "emergency", "store notes", "delivery notes", "customer notes", "pickup notes",
            "drop-off notes", "dropoff notes", "directions", "recenter", "center map", "compass",
            "pause orders", "pause dash", "end dash", "call customer", "message customer", "chat",
            "arrived", "arrived at store", "arrived at merchant", "arrived at customer",
            "notifications", "more options", "filter", "search", "account", "profile", "schedule",
            "ratings", "hotspots", "promos", "promo", "earnings", "waybill", "trip planner",
            "coffee mug", "home", "navigate up", "go back", "cancel", "confirm", "dismiss",
            "submit", "continue", "next", "ok", "okay", "yes", "no", "expand", "collapse",
            "drag handle", "bottom sheet", "start pickup", "your route", "in progress",
            "current dash", "pause after last stop", "add time", "mapbox", "stops remaining",
            "call", "message", "resume", "end", "dash paused", "zone offer wait",
            "[icon]", "high pay for pro shoppers", "high pay for pro shopper", "high pay",
            "high-paying offer", "high paying", "pro shoppers", "pro shopper",
            "pro shopper bonus", "pro shopper pay", "top shopper", "preferred shopper",
            "signature required", "id required", "alcohol delivery"
        )

        private val LEADING_ICON_TAG_REGEX = Regex("""^\s*\[icon\]\s*""", RegexOption.IGNORE_CASE)
        private val DELIVER_BY_LINE_REGEX = Regex("""^deliver\s+by\b""", RegexOption.IGNORE_CASE)
        private val PICK_UP_BY_LINE_REGEX = Regex("""^pick\s*up\s+by\b""", RegexOption.IGNORE_CASE)

        fun stripLeadingIconTag(raw: String): String =
            raw.replace(LEADING_ICON_TAG_REGEX, "").trim()

        fun isUiChromeLabel(candidate: String): Boolean {
            val rawLower = candidate.trim().lowercase(Locale.US)
            if (rawLower.isEmpty() || rawLower == "unknown merchant") return true
            val stripped = stripLeadingIconTag(candidate).lowercase(Locale.US)
            if (stripped.isEmpty() || stripped == "unknown merchant") return true
            return UI_CHROME_LABELS.any { tok ->
                rawLower == tok || rawLower.startsWith("$tok ") || rawLower.startsWith("$tok:") || rawLower.startsWith("$tok,") ||
                    stripped == tok || stripped.startsWith("$tok ") || stripped.startsWith("$tok:") || stripped.startsWith("$tok,")
            } || stripped.contains("high pay for pro shopper") || stripped.contains("pro shoppers")
        }

        fun isCustomerOrMenuItemLabel(candidate: String): Boolean {
            val trimmed = candidate.trim()
            if (trimmed.isEmpty()) return true
            val lower = trimmed.lowercase(Locale.US)

            // Explicitly reject DoorDash customer names formatted as "FirstName L" (e.g. "Mone't G", "Chris M", "tyler t")
            val isExplicitKnownBrand = KNOWN_MERCHANT_HINTS.any { hint ->
                lower == hint || (hint.length >= 5 && lower.contains(hint) && !lower.contains("sauce") && !lower.contains("taco") && !lower.contains("burrito"))
            }
            if (CUSTOMER_INITIAL_NAME_REGEX.matches(trimmed) && !isExplicitKnownBrand) {
                return true
            }

            // Reject food/condiment/checklist items (e.g. "Chipotle Sauce", "Drink, Dessert", "Frequently missed")
            // unless it explicitly names a full restaurant chain like "Chipotle Mexican Grill" or "Taco Bell"
            val isFullChainBrand = lower.contains("chipotle mexican grill") ||
                lower.contains("taco bell") ||
                lower.contains("mcdonald") ||
                lower.contains("ihop") ||
                lower.contains("wawa") ||
                lower.contains("chick-fil-a") ||
                lower.contains("wingstop") ||
                lower.contains("panera") ||
                lower.contains("burger king") ||
                lower.contains("pizza hut") ||
                lower.contains("papa john") ||
                lower.contains("starbucks") ||
                lower.contains("dunkin") ||
                lower.contains("raising cane") ||
                lower.contains("panda express") ||
                lower.contains("wendy") ||
                lower.contains("popeyes") ||
                lower.contains("subway") ||
                lower.contains("jersey mike") ||
                lower.contains("firehouse")
            if (!isFullChainBrand && MENU_ITEM_MODIFIER_WORDS.any { word ->
                    Regex("""\b${Regex.escape(word)}\b""", RegexOption.IGNORE_CASE).containsMatchIn(lower)
                }
            ) {
                return true
            }

            // Reject "Chipotle ..." condiment variants even if truncated (e.g. "Chipotle Sauce...")
            if (lower.startsWith("chipotle ") && !lower.contains("mexican") && !lower.contains("grill") && !lower.contains("#") && !lower.contains("(")) {
                return true
            }

            return false
        }

        /**
         * Extracts ordered pickup store names from DoorDash's "Your route" screen, e.g.:
         *   In progress
         *   IHOP (4507)
         *   Pickup • 11:48 PM
         *   Wawa (0692)
         *   Pickup • 11:55 PM
         *   Liam T
         *   Drop off • 12:06 AM
         */
        fun extractDoorDashRoutePickups(rawText: String): List<String> {
            val lines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val pickups = mutableListOf<String>()
            for (i in lines.indices) {
                if (ROUTE_PICKUP_TIME_LINE_REGEX.containsMatchIn(lines[i])) {
                    val prev = lines.getOrNull(i - 1)?.trim().orEmpty()
                    if (prev.length in 2..64 &&
                        !isUiChromeLabel(prev) &&
                        !isCustomerOrMenuItemLabel(prev) &&
                        !ROUTE_PICKUP_TIME_LINE_REGEX.containsMatchIn(prev) &&
                        !ROUTE_DROPOFF_TIME_LINE_REGEX.containsMatchIn(prev)
                    ) {
                        pickups.add(prev)
                    }
                }
            }
            return pickups.distinctBy { it.lowercase(Locale.US) }
        }

        fun extractDoorDashRouteDropoffCount(rawText: String): Int {
            return rawText.lines().count { line ->
                ROUTE_DROPOFF_TIME_LINE_REGEX.containsMatchIn(line.trim())
            }
        }

        private val PICKUP_ITEM_COUNT_LINE_REGEX = Regex(
            """^\d+\s+items?\b""",
            RegexOption.IGNORE_CASE
        )

        private val GENERIC_CUSTOMER_PLACEHOLDER_REGEX = Regex(
            """^customer(?:\s+\d+)?$""",
            RegexOption.IGNORE_CASE
        )

        fun isGenericCustomerPlaceholder(label: String): Boolean {
            return label.isBlank() || GENERIC_CUSTOMER_PLACEHOLDER_REGEX.matches(label.trim())
        }

        private fun isSafeCustomerNameCandidate(candidate: String): Boolean {
            val trimmed = candidate.trim()
            if (trimmed.length !in 2..32) return false
            if (trimmed.any { it.isDigit() || it == '$' || it == '•' || it == ':' }) return false
            if (isUiChromeLabel(trimmed)) return false
            if (isGenericCustomerPlaceholder(trimmed)) return false
            if (ROUTE_PICKUP_TIME_LINE_REGEX.containsMatchIn(trimmed)) return false
            if (ROUTE_DROPOFF_TIME_LINE_REGEX.containsMatchIn(trimmed)) return false
            if (PICKUP_ITEM_COUNT_LINE_REGEX.containsMatchIn(trimmed)) return false
            if (STREET_ADDRESS_REGEX.containsMatchIn(trimmed)) return false
            val lower = trimmed.lowercase(Locale.US)
            if (KNOWN_MERCHANT_HINTS.any { hint -> lower.contains(hint) }) return false
            if (MENU_ITEM_MODIFIER_WORDS.any { word -> lower == word || lower.contains(" $word") || lower.contains("$word ") }) {
                return false
            }
            return CUSTOMER_INITIAL_NAME_REGEX.matches(trimmed) ||
                Regex("""^[A-Za-z][A-Za-z'\-]{1,18}(?:\s+[A-Za-z][A-Za-z'\-]{0,18})?$""").matches(trimmed)
        }

        /**
         * Extracts customer names ONLY from active DoorDash delivery screens:
         *  - Route screen: line immediately above `Drop off • 7:21 PM` (e.g. "Lotus A", "Ciara J")
         *  - Pickup checklist screen ("Start pickup" / "N orders"): line immediately above
         *    `1 item • ...` / `11 items • ...` (e.g. "Mone't G", "tyler t")
         * Strictly rejects UI chrome, merchant brands, addresses, and menu item labels.
         */
        fun extractDoorDashCustomerNames(rawText: String): List<String> {
            val lines = rawText.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val lowerAll = rawText.lowercase(Locale.US)
            val names = mutableListOf<String>()

            // 1. Route screen "Drop off • <time>" anchors
            for (i in lines.indices) {
                if (ROUTE_DROPOFF_TIME_LINE_REGEX.containsMatchIn(lines[i])) {
                    val prev = lines.getOrNull(i - 1)?.trim().orEmpty()
                    if (isSafeCustomerNameCandidate(prev)) {
                        names.add(prev)
                    }
                }
            }

            // 2. Pickup checklist screen ("Start pickup" / "Pick up by" / "N orders") item anchors
            val isPickupChecklist = lowerAll.contains("start pickup") ||
                lowerAll.contains("pick up by") ||
                lowerAll.contains("pickup by") ||
                Regex("""\b\d+\s+orders?\b""").containsMatchIn(lowerAll)
            if (isPickupChecklist) {
                for (i in lines.indices) {
                    if (PICKUP_ITEM_COUNT_LINE_REGEX.containsMatchIn(lines[i])) {
                        val prev = lines.getOrNull(i - 1)?.trim().orEmpty()
                        if (isSafeCustomerNameCandidate(prev) && CUSTOMER_INITIAL_NAME_REGEX.matches(prev)) {
                            names.add(prev)
                        }
                    }
                }
            }

            // 3. Active delivery / pickup contact card (e.g. "Deliver by 5:30 PM" or "Pick up by 9:22 PM" -> "Jordan M" -> "Call" / "Message")
            val hasDropoffContactBar = (lowerAll.contains("call") && lowerAll.contains("message")) &&
                (lowerAll.contains("deliver by") ||
                    lowerAll.contains("pick up by") ||
                    lowerAll.contains("pickup by") ||
                    lowerAll.contains("pick up order") ||
                    lowerAll.contains("verify items") ||
                    lowerAll.contains("scan receipt") ||
                    lowerAll.contains("confirm pickup") ||
                    lowerAll.contains("waiting for order") ||
                    lowerAll.contains("arrived") ||
                    lowerAll.contains("leave at door") ||
                    lowerAll.contains("hand it to me") ||
                    lowerAll.contains("meet at door") ||
                    lowerAll.contains("complete delivery"))
            if (lowerAll.contains("deliver by") ||
                lowerAll.contains("pick up by") ||
                lowerAll.contains("pickup by") ||
                hasDropoffContactBar
            ) {
                for (i in lines.indices) {
                    if (DELIVER_BY_LINE_REGEX.containsMatchIn(lines[i])) {
                        for (offset in 1..2) {
                            val next = lines.getOrNull(i + offset)?.trim().orEmpty()
                            if (next.isEmpty()) continue
                            val nextLower = next.lowercase(Locale.US)
                            if (nextLower == "call" || nextLower == "message") break
                            if (isSafeCustomerNameCandidate(next)) {
                                names.add(next)
                                break
                            }
                        }
                    } else if (PICK_UP_BY_LINE_REGEX.containsMatchIn(lines[i])) {
                        for (offset in 1..2) {
                            val next = lines.getOrNull(i + offset)?.trim().orEmpty()
                            if (next.isEmpty()) continue
                            val nextLower = next.lowercase(Locale.US)
                            if (nextLower == "call" || nextLower == "message" || nextLower == "pick up order" || nextLower == "verify items" || nextLower == "scan receipt") {
                                break
                            }
                            val followedByContact = lines.getOrNull(i + offset + 1)?.trim()?.lowercase(Locale.US) in setOf(
                                "call", "call customer", "message"
                            )
                            if (isSafeCustomerNameCandidate(next) &&
                                (CUSTOMER_INITIAL_NAME_REGEX.matches(next) || followedByContact)
                            ) {
                                names.add(next)
                                break
                            }
                        }
                    }
                    val lineLower = lines[i].lowercase(Locale.US)
                    if (hasDropoffContactBar && (lineLower == "call" || lineLower == "call customer" || lineLower == "message")) {
                        val prev = lines.getOrNull(i - 1)?.trim().orEmpty()
                        if (isSafeCustomerNameCandidate(prev)) {
                            names.add(prev)
                        }
                    }
                }
            }

            return names.distinctBy { it.lowercase(Locale.US) }
        }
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
        val hasAddonPay = ADDON_PAY_REGEX.containsMatchIn(normalized)
        val hasAddonMiles = ADDON_MILES_REGEX.containsMatchIn(normalized)
        // Guard against DoorDash/Uber map "+$1.00" Peak Pay / Surge badges falsely triggering add-on mode!
        val isAddOn = explicitAddOnHint ||
            lower.contains("add delivery") ||
            lower.contains("add to route") ||
            lower.contains("add to your route") ||
            lower.contains("add-on") ||
            lower.contains("on your route") ||
            lower.contains("additional delivery") ||
            lower.contains("additional order") ||
            lower.contains("+1 delivery") ||
            (hasAddonPay && hasAddonMiles) ||
            (hasAddonMiles && !lower.contains("peak pay") && !lower.contains("promo"))

        // 1. Payout extraction + Missing Decimal Recovery (never invents if absent)
        val payoutExtraction = extractPayout(normalized, isAddOn)

        // 2. Mileage extraction + Incorrect OCR Mileage sanity validation (never invents if absent)
        val mileageExtraction = extractMileage(normalized, isAddOn, platform)

        // 3. Shopping item & unit counts (parsed before duration fallback so items inform shopping time)
        val (itemCount, unitCount) = extractShoppingItemsAndUnits(normalized)
        val hasExplicitShoppingPhrase = SHOPPING_EXPLICIT_PHRASES.any { lower.contains(it) }
        val hasShoppingMerchant = SHOPPING_MERCHANT_BRANDS.any { lower.contains(it) }
        val hasRestaurantKeywords = RESTAURANT_KEYWORDS.any { lower.contains(it) }
        val hasShoppingEvidence = itemCount > 0 || hasExplicitShoppingPhrase || hasShoppingMerchant
        // Red Card alone on a restaurant order (e.g. Raising Cane's) is NOT a shopping order!
        val isShopping = platform == DeliveryPlatform.SHIPT ||
            itemCount > 0 ||
            hasExplicitShoppingPhrase ||
            (hasShoppingMerchant && !hasRestaurantKeywords)

        // 4. Duration extraction (accounts for shopping item workload when duration is not explicitly listed)
        val extractedMinutes = extractMinutes(normalized, platform)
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
        val stackMatch = STACK_COUNT_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val stopsMatch = STOPS_COUNT_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val uberParenStackMatch = UBER_PAREN_STACK_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val explicitCustomers = extractCustomerLabels(cleanedLines)
        val genericDropoffCount = countGenericCustomerDropoffs(cleanedLines)
        val explicitPickups = PICKUP_COUNT_REGEX.find(normalized)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val expectedPickupsHint = when {
            explicitPickups != null -> explicitPickups.coerceAtLeast(1)
            stopsMatch != null && stopsMatch >= 4 -> (stopsMatch - maxOf(genericDropoffCount, 2)).coerceIn(1, 3)
            stopsMatch == 3 && genericDropoffCount == 1 -> 2
            else -> 1
        }
        val extractedMerchants = extractMerchants(cleanedLines, expectedPickupsHint)
        val primaryMerchant = extractedMerchants.firstOrNull() ?: "Unknown Merchant"
        val merchantLocationId = buildMerchantLocationId(platform, primaryMerchant)
        val distinctMerchantCount = extractedMerchants.distinctBy { it.lowercase(Locale.US) }.size

        // DoorDash counts pickups + customer drop-offs together in "X stops":
        // - "2 stops" = 1 pickup + 1 customer drop-off (SINGLE delivery, NOT 2x stack!)
        // - "3 stops" = 1 pickup + 2 drop-offs (2x stack) OR 2 pickups + 1 drop-off (DoubleDash)
        // - "4 stops" = 2 pickups + 2 drop-offs (2x stack) unless explicit 1 pickup or 3 drop-off lines
        val stopsDerivedDropoffs = when {
            stopsMatch == null -> 1
            stackMatch != null -> stackMatch
            genericDropoffCount >= 2 -> genericDropoffCount
            explicitPickups != null && stopsMatch > explicitPickups -> (stopsMatch - explicitPickups).coerceAtLeast(1)
            stopsMatch <= 2 -> if (isAddOn && stopsMatch == 2) 2 else 1
            stopsMatch == 3 -> if (distinctMerchantCount >= 2 && genericDropoffCount == 1) 1 else 2
            stopsMatch == 4 -> if (genericDropoffCount == 3) 3 else 2
            stopsMatch % 2 == 0 -> (stopsMatch / 2).coerceAtMost(4)
            else -> (stopsMatch - maxOf(distinctMerchantCount, 2)).coerceIn(2, 4)
        }

        val inferredDropoffs = maxOf(
            1,
            stackMatch ?: 1,
            stopsDerivedDropoffs,
            uberParenStackMatch ?: 1,
            explicitCustomers.size,
            genericDropoffCount,
            if (lower.contains("stacked") || lower.contains("batch") || lower.contains("bundle")) 2 else 1
        )
        val stopsDerivedPickups = if (stopsMatch != null && stopsMatch > inferredDropoffs) {
            (stopsMatch - inferredDropoffs).coerceIn(1, 4)
        } else {
            1
        }
        val pickupCount = maxOf(
            1,
            explicitPickups ?: maxOf(distinctMerchantCount, stopsDerivedPickups)
        ).coerceAtMost(maxOf(inferredDropoffs, distinctMerchantCount, explicitPickups ?: 1))

        val isStacked = !isAddOn && (inferredDropoffs > 1 || pickupCount > 1)
        val isMixedStack = isStacked && hasShoppingEvidence && hasRestaurantKeywords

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
        val isHeavyItem = lower.contains("heavy item") ||
            lower.contains("heavy pay") ||
            lower.contains("heavy order") ||
            lower.contains("bulky") ||
            lower.contains("case of water") ||
            lower.contains("cases of water") ||
            lower.contains("kitty litter") ||
            lower.contains("cat litter") ||
            lower.contains("40 lb") ||
            lower.contains("50 lb")
        if (isHeavyItem) {
            requirements.add(OrderRequirement.HEAVY_ITEM)
        }

        val workflowType = when {
            OrderRequirement.PIN_REQUIRED in requirements -> DeliveryWorkflowType.PIN_DELIVERY
            OrderRequirement.SIGNATURE_REQUIRED in requirements ||
                OrderRequirement.ID_VERIFICATION in requirements -> DeliveryWorkflowType.SIGNATURE_DELIVERY
            isShopping -> DeliveryWorkflowType.SHOPPING_CHECKOUT
            lower.contains("hand it to me") || lower.contains("hand to customer") || lower.contains("handoff") ||
                lower.contains("meet at door") || lower.contains("meet outside") ->
                DeliveryWorkflowType.HANDOFF_DELIVERY
            OrderRequirement.PHOTO_REQUIRED in requirements -> DeliveryWorkflowType.PHOTO_DELIVERY
            else -> DeliveryWorkflowType.STANDARD
        }

        val potentialAdditionalTip = payoutExtraction.hasPlusIndicator ||
            lower.contains("total will be higher") ||
            lower.contains("incl. tips") ||
            lower.contains("includes expected tip") ||
            lower.contains("incl. expected tip") ||
            lower.contains("expected tip") ||
            lower.contains("upfront tip") ||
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
            fingerprint = fingerprint,
            isHeavyItem = isHeavyItem,
            hasExplicitDuration = extractedMinutes != null && extractedMinutes in 2..240
        )
    }

    private fun detectPlatform(lower: String, hint: DeliveryPlatform): DeliveryPlatform = when {
        lower.contains("ubereats") || lower.contains("uber eats") || lower.contains("uber driver") ||
            lower.contains("trip radar") || lower.contains("includes expected tip") ||
            lower.contains("incl. expected tip") || lower.contains("i'm interested") ->
            DeliveryPlatform.UBER_EATS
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

    private data class ScoredMoneyCandidate(
        val parsedValue: Double,
        val recoveredDecimal: Boolean,
        val hasLeadingPlus: Boolean,
        val hasTrailingPlus: Boolean,
        val priorityScore: Int,
        val index: Int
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

        val allMatches = MONEY_REGEX.findAll(text).toList()
        // Filter out hourly rates (e.g. "$15.75/hr") when another offer payout exists
        val nonHourlyMatches = allMatches.filter { m ->
            val after = text.substring((m.range.last + 1).coerceAtMost(text.length))
            !HOURLY_RATE_SUFFIX_REGEX.containsMatchIn(after)
        }
        val matches = if (nonHourlyMatches.isNotEmpty()) nonHourlyMatches else allMatches
        if (matches.isEmpty()) {
            return PayoutParseResult(
                payout = null,
                recoveredDecimal = false,
                hasPlusIndicator = false,
                holdReason = "Payout missing from capture"
            )
        }

        val candidates = matches.mapIndexedNotNull { idx, m ->
            val wholePart = m.groupValues[2]
            val centsPart = m.groupValues[3]
            val hasLeadingPlus = m.groupValues[1] == "+"
            val hasTrailingPlus = m.groupValues[4] == "+"

            val (value, recovered) = if (centsPart.isNotEmpty()) {
                val normalizedCents = if (centsPart.length == 1) "${centsPart}0" else centsPart
                ("$wholePart.$normalizedCents".toDoubleOrNull() ?: return@mapIndexedNotNull null) to false
            } else {
                val rawInt = wholePart.toIntOrNull() ?: return@mapIndexedNotNull null
                if (wholePart.length in 3..4 && rawInt >= 250 && (rawInt / 100.0) in 2.50..99.99) {
                    (rawInt / 100.0) to true
                } else {
                    rawInt.toDouble() to false
                }
            }
            if (value <= 0.0) return@mapIndexedNotNull null

            val rawBeforeStart = (m.range.first - 48).coerceAtLeast(0)
            val prevMatchEnd = if (idx > 0) matches[idx - 1].range.last + 1 else 0
            val boundedBeforeStart = maxOf(rawBeforeStart, prevMatchEnd)
            val beforeCtx = text.substring(boundedBeforeStart, m.range.first).lowercase(Locale.US)
            val beforeSameLine = beforeCtx.substringAfterLast('\n')

            val rawAfterEnd = (m.range.last + 48).coerceAtMost(text.length)
            val nextMatchStart = if (idx + 1 < matches.size) matches[idx + 1].range.first else text.length
            val boundedAfterEnd = minOf(rawAfterEnd, nextMatchStart)
            val afterCtx = text.substring((m.range.last + 1).coerceAtMost(text.length), boundedAfterEnd).lowercase(Locale.US)
            val nearCtx = "$beforeCtx $afterCtx"

            var score = 0
            // Strong positive offer-payout anchors (DoorDash, Uber Driver, Shipt)
            if (afterCtx.contains("guaranteed") || beforeCtx.contains("guaranteed") ||
                afterCtx.contains("incl. tips") || afterCtx.contains("includes expected tip") ||
                afterCtx.contains("incl. expected tip") || afterCtx.contains("expected tip") ||
                afterCtx.contains("upfront tip") || afterCtx.contains("total will be higher") ||
                afterCtx.contains("total may be higher") || beforeCtx.contains("this offer") ||
                afterCtx.contains("est. pay") || afterCtx.contains("est pay") ||
                beforeCtx.contains("new order") || beforeCtx.contains("exclusive") ||
                beforeCtx.contains("trip radar") || beforeCtx.contains("delivery") ||
                beforeCtx.contains("shop & pay") || beforeCtx.contains("shop and pay") ||
                beforeCtx.contains("package") || afterCtx.contains("mi) total") ||
                afterCtx.contains("mins (") || afterCtx.contains("min (")
            ) {
                score += 60
            }
            if (isAddOn) {
                if (hasLeadingPlus && value >= 2.0) score += 50
            } else {
                // On non-add-on screens, a leading "+$1.00" or "+$2.00" is almost always a background map Peak Pay / Surge badge!
                if (hasLeadingPlus && value <= 5.0) score -= 90
            }
            // Penalize promo / peak pay / surge / per-order pills
            if (nearCtx.contains("peak pay") || nearCtx.contains("promo") || nearCtx.contains("surge") ||
                nearCtx.contains("bonus") || nearCtx.contains("boost") || afterCtx.contains("/order") ||
                afterCtx.contains("per order") || afterCtx.contains("extra")
            ) {
                score -= 80
            }
            // Penalize Uber Driver persistent top map earnings pill ("$48.20 Today's earnings" / "Last trip")
            // and DoorDash persistent top map pill ("$69.15\nThis dash") without penalizing the next offer payout below it!
            val isShiftEarningsPill =
                afterCtx.contains("this dash") || beforeSameLine.contains("this dash") ||
                afterCtx.contains("dash total") || beforeSameLine.contains("dash total") ||
                afterCtx.contains("today's earnings") || beforeSameLine.contains("today's earnings") ||
                afterCtx.contains("last trip") || beforeSameLine.contains("last trip") ||
                afterCtx.contains("finding trips") || afterCtx.contains("you're online") ||
                afterCtx.contains("uber pro") || afterCtx.contains("quest") ||
                beforeSameLine.contains("today") || afterCtx.contains("today's") ||
                beforeSameLine.contains("so far") || beforeSameLine.contains("wallet") ||
                beforeSameLine.contains("balance")
            if (isShiftEarningsPill) {
                score -= 95
            }
            if (beforeCtx.contains("base pay") || beforeCtx.contains("customer tip") || beforeCtx.contains("doordash pay")) {
                score -= 35
            }
            // Deprioritize tiny map promo chips (< $2.00) when realistic order payouts (>= $2.00) exist
            if (value < 2.0) {
                score -= 55
            } else if (value in 2.0..250.0) {
                score += 15
            }
            // Prefer explicit cents ($14.25) over bare integer badges ($1)
            if (centsPart.isNotEmpty() || recovered) {
                score += 10
            }

            ScoredMoneyCandidate(
                parsedValue = value,
                recoveredDecimal = recovered,
                hasLeadingPlus = hasLeadingPlus,
                hasTrailingPlus = hasTrailingPlus,
                priorityScore = score,
                index = idx
            )
        }

        if (candidates.isEmpty()) {
            return PayoutParseResult(
                payout = null,
                recoveredDecimal = false,
                hasPlusIndicator = false,
                holdReason = "Invalid payout amount"
            )
        }

        val best = candidates.sortedWith(
            compareByDescending<ScoredMoneyCandidate> { it.priorityScore }
                .thenBy { it.index }
        ).first()

        return validatePayoutValue(
            value = best.parsedValue,
            recoveredDecimal = best.recoveredDecimal,
            hasTrailingPlus = best.hasTrailingPlus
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

    private fun extractMileage(
        text: String,
        isAddOn: Boolean,
        platform: DeliveryPlatform = DeliveryPlatform.DOORDASH
    ): MileageParseResult {
        if (!isAddOn) {
            // Prefer explicit "X.X mi total" or "(X.X mi) total" shown on DoorDash and Uber Eats
            TOTAL_MILES_REGEX.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { totalMiles ->
                if (totalMiles in 0.05..85.0) {
                    return MileageParseResult(miles = totalMiles, holdReason = null)
                }
            }
        }

        val matches = MILES_REGEX.findAll(text).toList()
        if (matches.isEmpty()) {
            return MileageParseResult(
                miles = null,
                holdReason = "Mileage missing from capture"
            )
        }

        // Uber Driver 2-part distance format:
        // e.g. "4 mins (0.8 mi) away" + "22 mins (5.1 mi) trip" OR two "X mins (Y.Y mi)" pickup+dropoff legs
        val lower = text.lowercase(Locale.US)
        val uberPairs = if (!isAddOn && platform == DeliveryPlatform.UBER_EATS) {
            UBER_TIME_MILE_PAIR_REGEX.findAll(text).toList()
        } else {
            emptyList()
        }
        if (uberPairs.size == 2) {
            val leg1 = uberPairs[0].groupValues[2].toDoubleOrNull()
            val leg2 = uberPairs[1].groupValues[2].toDoubleOrNull()
            if (leg1 != null && leg2 != null && leg1 > 0.0 && leg2 > 0.0 && (leg1 + leg2) <= 85.0) {
                return MileageParseResult(miles = leg1 + leg2, holdReason = null)
            }
        }
        if (!isAddOn && matches.size == 2 && (lower.contains("away") || lower.contains("pickup")) && (lower.contains("trip") || lower.contains("drop"))) {
            val part1 = matches[0].groupValues[2].replace(',', '.').toDoubleOrNull()
            val part2 = matches[1].groupValues[2].replace(',', '.').toDoubleOrNull()
            if (part1 != null && part2 != null && part1 > 0.0 && part2 > 0.0 && (part1 + part2) <= 85.0) {
                return MileageParseResult(miles = part1 + part2, holdReason = null)
            }
        }

        val chosen = if (isAddOn) {
            matches.firstOrNull { it.groupValues[1] == "+" } ?: matches.first()
        } else {
            matches.first()
        }
        val rawMiles = chosen.groupValues[2].replace(',', '.').toDoubleOrNull()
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

    private fun extractMinutes(
        text: String,
        platform: DeliveryPlatform = DeliveryPlatform.DOORDASH
    ): Int? {
        TOTAL_MINUTES_REGEX.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { totalMin ->
            if (totalMin in 2..240) return totalMin
        }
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
        if (platform == DeliveryPlatform.UBER_EATS) {
            val uberPairs = UBER_TIME_MILE_PAIR_REGEX.findAll(text).toList()
            if (uberPairs.size == 2) {
                val m1 = uberPairs[0].groupValues.getOrNull(1)?.toIntOrNull()
                val m2 = uberPairs[1].groupValues.getOrNull(1)?.toIntOrNull()
                if (m1 != null && m2 != null && (m1 + m2) in 2..240) {
                    return m1 + m2
                }
            }
        }
        val minMatches = MINUTES_REGEX.findAll(text).toList()
        val lower = text.lowercase(Locale.US)
        if (minMatches.size == 2 && (lower.contains("away") || lower.contains("pickup")) && (lower.contains("trip") || lower.contains("drop"))) {
            val m1 = minMatches[0].groupValues.getOrNull(2)?.toIntOrNull()
            val m2 = minMatches[1].groupValues.getOrNull(2)?.toIntOrNull()
            if (m1 != null && m2 != null && (m1 + m2) in 2..240) {
                return m1 + m2
            }
        }
        return minMatches.firstOrNull()?.groupValues?.getOrNull(2)?.toIntOrNull()
    }

    private fun extractMerchants(
        lines: List<String>,
        expectedPickupsHint: Int = 1
    ): List<String> {
        // Highest priority for Shipt selected offer cards: "Shop at:\nTarget - Chester"
        // Prevents map labels behind the sheet (e.g. "Cracker Barrel Old Country Store") from winning.
        val shopAtPattern = Regex("""^(?:shop\s+at|pickup\s+at|pick\s+up\s+at)\s*:?\s*(.*)$""", RegexOption.IGNORE_CASE)
        val shopAtMerchants = mutableListOf<String>()
        for (i in lines.indices) {
            val match = shopAtPattern.find(lines[i].trim()) ?: continue
            val inline = match.groupValues[1].trim()
            val candidate = if (inline.length >= 2) {
                inline
            } else {
                lines.drop(i + 1).firstOrNull { next ->
                    val t = next.trim()
                    t.length >= 2 &&
                        !t.equals("deliver to:", ignoreCase = true) &&
                        !t.equals("deliver to", ignoreCase = true) &&
                        !STREET_ADDRESS_REGEX.containsMatchIn(t) &&
                        !CITY_STATE_ZIP_REGEX.matches(t)
                }?.trim().orEmpty()
            }
            if (candidate.length >= 2 && !isCustomerOrMenuItemLabel(candidate)) {
                shopAtMerchants.add(candidate)
            }
        }
        if (shopAtMerchants.isNotEmpty()) {
            return shopAtMerchants.distinctBy { it.lowercase(Locale.US) }
        }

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

        // Filter out map watermarks, UI chrome, badges (Red Card, Pizza Bag), dropoff labels, prompts, and addresses
        val ignoredExactOrPrefix = listOf(
            "accept", "decline", "doordash", "dasher", "uber eats", "uber driver", "shipt",
            "new order", "new delivery", "add to your route", "shop & deliver", "shop and deliver",
            "shop & pay", "shop and pay", "red card", "red card required",
            "pizza bag", "pizza bag required", "catering bag", "catering bag required",
            "id check", "id verification", "signature required", "pin required", "cash on delivery",
            "alcohol", "heavy item", "heavy order", "heavy pay",
            "guaranteed", "guaranteed (incl. tip)", "incl. tip", "incl. tips", "includes expected tip",
            "expected tip", "est. tip", "total will be higher", "leave at door", "hand it to me",
            "exclusive", "trip radar", "match", "i'm interested", "im interested", "tap to accept", "package", "delivery", "connect",
            "opportunity", "high paying offer", "high pay for pro shoppers", "high pay",
            "pro shoppers", "pro shopper", "priority access", "top dasher", "platinum", "gold", "silver",
            "[icon]",
            "google map", "google maps", "map", "my location", "zoom in", "zoom out",
            "review your order", "available orders", "open metro", "my orders",
            "offered orders", "claim", "claim order", "claim bundle", "claim offer", "claimed", "prepaid",
            "shop at", "deliver to", "deliver between", "delivery only", "promo pay", "promo pay included",
            "delivery address", "time estimates", "add note", "save a note",
            "shopping details", "for items not found", "contact member", "shopped items",
            "mark as delivered", "start shop", "head to store", "process order",
            "deliver order", "order details", "view offer details", "special requests", "early ok",
            "customer dropoff", "customer drop-off", "customer drop off", "customer",
            "drop off", "drop-off", "dropoff", "pickup", "pick up", "navigate", "back", "close", "done",
            "today", "tomorrow", "est. pay", "estimated pay", "deliver by", "pickup by",
            "delivery window", "items", "unique", "units", "total", "you're online", "finding trips",
            "this dash", "this dash so far", "continue dashing", "offers accepted", "total online time",
            "this offer", "doordash pay", "base pay", "customer tips", "contains a priority offer",
            "does not lower acceptance rate", "are you sure you want to decline", "dasher rewards",
            "accept offer", "decline offer",
            "uber", "uber pro", "today's earnings", "last trip", "go online", "you're offline",
            "boost+", "boost", "surge", "add delivery", "add to route", "additional delivery",
            "includes upfront tip", "incl. expected tip", "upfront tip", "meet at door", "meet outside",
            "verify order", "verify id", "pin code", "multiple pickups", "tap to match", "request",
            "trip details", "see details", "no thanks", "skip", "pass", "courier"
        ) + UI_CHROME_LABELS

        val indexedCandidates = lines.mapIndexedNotNull { idx, line ->
            val trimmed = stripLeadingIconTag(line.trim())
            val lower = trimmed.lowercase(Locale.US)
            val isKnownHint = KNOWN_MERCHANT_HINTS.any { hint -> lower.contains(hint) } && !isCustomerOrMenuItemLabel(trimmed)
            // Filter out cropped left-edge Google Map OCR fragments (e.g., "sterfield", "due Av") that start lowercase
            val isCroppedLowercaseFragment = trimmed.firstOrNull()?.isLowerCase() == true && !isKnownHint
            val keep = !trimmed.endsWith("?") &&
                !isCroppedLowercaseFragment &&
                !isUiChromeLabel(trimmed) &&
                !isCustomerOrMenuItemLabel(trimmed) &&
                !MONEY_REGEX.containsMatchIn(trimmed) &&
                !MILES_REGEX.containsMatchIn(trimmed) &&
                !MINUTES_REGEX.containsMatchIn(trimmed) &&
                !SHOPPING_ITEMS_UNITS_REGEX.containsMatchIn(trimmed) &&
                !SHOPPING_UNIQUE_TOTAL_REGEX.containsMatchIn(trimmed) &&
                !STACK_COUNT_REGEX.containsMatchIn(trimmed) &&
                !STOPS_COUNT_REGEX.containsMatchIn(trimmed) &&
                !UBER_PAREN_STACK_REGEX.containsMatchIn(trimmed) &&
                !TIME_WINDOW_LINE_REGEX.matches(trimmed) &&
                !STREET_ADDRESS_REGEX.containsMatchIn(trimmed) &&
                !MAP_ROAD_LABEL_REGEX.matches(trimmed) &&
                !CROSS_STREET_REGEX.containsMatchIn(trimmed) &&
                !CITY_STATE_ZIP_REGEX.matches(trimmed) &&
                !CITY_STATE_NO_ZIP_REGEX.matches(trimmed) &&
                !GENERIC_CUSTOMER_DROPOFF_REGEX.matches(trimmed) &&
                !ROUTE_PICKUP_TIME_LINE_REGEX.containsMatchIn(trimmed) &&
                !ROUTE_DROPOFF_TIME_LINE_REGEX.containsMatchIn(trimmed) &&
                !trimmed.all { it.isDigit() || it == ':' || it == '.' || it == '%' || it == ' ' } &&
                ignoredExactOrPrefix.none { tok ->
                    lower == tok || lower.startsWith("$tok ") || lower.startsWith("$tok:") || lower.startsWith("$tok,")
                } &&
                trimmed.length in 2..64
            if (keep) idx to trimmed else null
        }

        val candidates = indexedCandidates.map { it.second }

        // Prefer recognized store / restaurant names first (e.g., "Raising Cane's", "Panda Express (3058)", "Saffron Indian Cuisine")
        val knownMatches = candidates
            .filter { cand ->
                val l = cand.lowercase(Locale.US)
                !isCustomerOrMenuItemLabel(cand) && KNOWN_MERCHANT_HINTS.any { hint -> l.contains(hint) }
            }
            .distinctBy { it.lowercase(Locale.US) }

        if (knownMatches.size >= 2) {
            return knownMatches
        }
        if (knownMatches.size == 1) {
            return if (expectedPickupsHint > 1) {
                (knownMatches + candidates.filterNot { it.equals(knownMatches.first(), ignoreCase = true) })
                    .distinctBy { it.lowercase(Locale.US) }
                    .take(expectedPickupsHint)
            } else {
                knownMatches
            }
        }

        // Next prefer merchant lines anchored right next to a street address or right after "Pick up by" / "stops ("
        // (avoids stray Google Map town names at the top of the screen beating the real restaurant in the bottom card)
        val structurallyAnchored = indexedCandidates
            .filter { (idx, _) ->
                val nextLine = lines.getOrNull(idx + 1).orEmpty()
                val next2Line = lines.getOrNull(idx + 2).orEmpty()
                val prevLine = lines.getOrNull(idx - 1).orEmpty().lowercase(Locale.US)
                STREET_ADDRESS_REGEX.containsMatchIn(nextLine) ||
                    STREET_ADDRESS_REGEX.containsMatchIn(next2Line) ||
                    prevLine.startsWith("pick up by") ||
                    prevLine.startsWith("pickup by") ||
                    prevLine.contains("incl. tips") ||
                    prevLine.contains("guaranteed") ||
                    STOPS_COUNT_REGEX.containsMatchIn(prevLine)
            }
            .map { it.second }
            .distinctBy { it.lowercase(Locale.US) }

        if (structurallyAnchored.isNotEmpty()) {
            return (structurallyAnchored + candidates)
                .distinctBy { it.lowercase(Locale.US) }
                .take(expectedPickupsHint.coerceAtLeast(1))
        }

        // Return single primary merchant candidate for single-pickup offers to avoid false multi-pickup stack flags
        return candidates
            .distinctBy { it.lowercase(Locale.US) }
            .take(expectedPickupsHint.coerceAtLeast(1))
    }

    private fun countGenericCustomerDropoffs(lines: List<String>): Int {
        return lines.count { line ->
            GENERIC_CUSTOMER_DROPOFF_REGEX.matches(line.trim())
        }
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
