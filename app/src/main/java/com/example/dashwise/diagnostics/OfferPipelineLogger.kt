package com.example.dashwise.diagnostics

import android.util.Log
import com.example.BuildConfig
import com.example.dashwise.model.DeliveryPlatform

enum class OfferPipelineStage {
    EVENT,
    SCREEN_TEXT,
    OCR,
    PARSING,
    RULES,
    OVERLAY
}

/**
 * Debug-build-only structured pipeline logger showing exactly where each offer succeeds or fails:
 * event, screen text/OCR, parsing, rules, or overlay.
 *
 * - Strictly gated by [BuildConfig.DEBUG] (no formatting or logging in release builds).
 * - Redacts customer names, street addresses, city/state/ZIP lines, phone numbers, and PIN codes
 *   before emitting any text snippet or failure reason.
 */
class OfferPipelineLogger(
    private val isEnabled: Boolean = BuildConfig.DEBUG,
    private val sink: (tag: String, message: String, isFailure: Boolean) -> Unit = { tag, msg, isFailure ->
        if (isFailure) Log.w(tag, msg) else Log.d(tag, msg)
    }
) {
    fun logStage(
        stage: OfferPipelineStage,
        outcome: String,
        platform: DeliveryPlatform? = null,
        offerRef: String? = null,
        reason: String? = null,
        rawSnippet: String? = null,
        isFailure: Boolean = false
    ) {
        if (!isEnabled) return
        val parts = mutableListOf<String>()
        parts += "stage=${stage.name}"
        parts += "outcome=$outcome"
        if (platform != null) parts += "platform=${platform.name}"
        if (!offerRef.isNullOrBlank()) parts += "offer=${offerRef.take(16)}"
        if (!reason.isNullOrBlank()) parts += "reason=${redactSensitiveText(reason).take(180)}"
        if (!rawSnippet.isNullOrBlank()) {
            parts += "snippet=\"${redactSensitiveText(rawSnippet).take(180)}\""
        }
        sink(TAG, parts.joinToString(" | "), isFailure)
    }

    fun logFailure(
        stage: OfferPipelineStage,
        reason: String,
        platform: DeliveryPlatform? = null,
        offerRef: String? = null,
        rawSnippet: String? = null
    ) {
        logStage(
            stage = stage,
            outcome = "FAIL",
            platform = platform,
            offerRef = offerRef,
            reason = reason,
            rawSnippet = rawSnippet,
            isFailure = true
        )
    }

    companion object {
        const val TAG = "DashWisePipeline"

        private val LABELED_CUSTOMER_OR_ADDRESS_REGEX = Regex(
            pattern = """(?im)^(\s*(?:deliver to|drop[\s-]?off(?:\s+at|\s+for|\s+to)?|hand(?:\s+it)?\s+to|leave at door(?:\s+for)?|customer(?:\s+name)?|recipient|order for|ship to)\s*[:\-]?\s*)(.+)$"""
        )
        private val INLINE_CUSTOMER_LABEL_REGEX = Regex(
            pattern = """(?i)\b(customer(?:\s+name)?|recipient|deliver to|hand(?:\s+it)?\s+to|order for)\s*[:\-]\s*([^|;\n,]{2,60})"""
        )
        private val STREET_ADDRESS_REGEX = Regex(
            pattern = """(?i)\b\d{1,6}\s+(?:[NSEW]\.?\s+)?[A-Za-z0-9][A-Za-z0-9.'\-]*(?:\s+[A-Za-z0-9.'\-]+){0,3}\s+(?:St|Street|Ave|Avenue|Rd|Road|Dr|Drive|Ln|Lane|Blvd|Boulevard|Ct|Court|Pl|Place|Way|Pkwy|Parkway|Cir|Circle|Ter|Terrace|Hwy|Highway|Pike|Trail|Trl)\b\.?(?:\s*,?\s*(?:Apt|Apartment|Suite|Ste|Unit|Fl|Floor|#)\s*[A-Za-z0-9\-]+)?"""
        )
        private val CITY_STATE_ZIP_REGEX = Regex(
            pattern = """\b[A-Z][a-zA-Z.'\-]+(?:\s+[A-Z][a-zA-Z.'\-]+)?,\s*[A-Z]{2}\s+\d{5}(?:-\d{4})?\b"""
        )
        private val APT_UNIT_REGEX = Regex(
            pattern = """(?i)\b(?:Apt|Apartment|Suite|Ste|Unit|Bldg|Building)\s*#?\s*[A-Za-z0-9\-]+\b"""
        )
        private val PHONE_REGEX = Regex(
            pattern = """(?<!\d)(?:\+?1[\s.\-]?)?(?:\(\d{3}\)|\d{3})[\s.\-]\d{3}[\s.\-]\d{4}(?!\d)"""
        )
        private val PIN_CODE_REGEX = Regex(
            pattern = """(?i)\b(?:PIN|passcode|verification code|delivery code)\s*(?:is|:|#)?\s*\d{3,8}\b"""
        )
        // Matches short "FirstName L" / "FirstName L." lines typical on DoorDash/Shipt stop cards (e.g. "Lotus A", "Ciara J.")
        private val FIRST_NAME_INITIAL_LINE_REGEX = Regex(
            pattern = """(?m)^(\s*)([A-Z][a-z]{2,15}\s+[A-Z]\.?)(\s*)$"""
        )
        private val SAFE_NON_NAME_FIRST_WORDS = setOf(
            "Deliver", "Pickup", "Pick", "Drop", "Shop", "Order", "Accept", "Decline", "Claim",
            "Match", "Offer", "Total", "Store", "Target", "Food", "Wawa", "Sheetz", "Sonic",
            "Dollar", "Promo", "Peak", "Drive", "Leave", "Hand", "Suite", "North", "South",
            "East", "West", "Main", "High", "Park", "Lake", "Pine", "Oak", "Elm", "Door"
        )
        private val MULTI_SPACE_REGEX = Regex("""\s+""")

        /**
         * Redacts PII (customer names, street addresses, city/state/ZIP, apartment numbers,
         * phone numbers, and PIN codes) while preserving financial/diagnostic fields.
         */
        fun redactSensitiveText(raw: String): String {
            if (raw.isEmpty()) return ""
            var out = raw
            out = PIN_CODE_REGEX.replace(out, "[REDACTED_PIN]")
            out = PHONE_REGEX.replace(out, "[REDACTED_PHONE]")
            out = STREET_ADDRESS_REGEX.replace(out, "[REDACTED_ADDR]")
            out = CITY_STATE_ZIP_REGEX.replace(out, "[REDACTED_ADDR]")
            out = APT_UNIT_REGEX.replace(out, "[REDACTED_ADDR]")
            out = LABELED_CUSTOMER_OR_ADDRESS_REGEX.replace(out) { match ->
                val label = match.groupValues[1]
                val value = match.groupValues[2].trim()
                val lowerVal = value.lowercase()
                if (lowerVal.startsWith("between ") || lowerVal.startsWith("by ") ||
                    lowerVal.contains("[redacted_") && !value.contains(",")
                ) {
                    match.value
                } else {
                    "${label}[REDACTED_CUSTOMER]"
                }
            }
            out = INLINE_CUSTOMER_LABEL_REGEX.replace(out) { match ->
                val label = match.groupValues[1]
                "$label: [REDACTED_CUSTOMER]"
            }
            out = FIRST_NAME_INITIAL_LINE_REGEX.replace(out) { match ->
                val lead = match.groupValues[1]
                val candidate = match.groupValues[2]
                val trail = match.groupValues[3]
                val firstWord = candidate.substringBefore(' ')
                if (firstWord in SAFE_NON_NAME_FIRST_WORDS) {
                    match.value
                } else {
                    "$lead[REDACTED_NAME]$trail"
                }
            }
            return out.replace(MULTI_SPACE_REGEX, " ").trim()
        }

        val shared: OfferPipelineLogger by lazy { OfferPipelineLogger() }
    }
}
