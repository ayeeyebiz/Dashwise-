package com.example.dashwise

import com.example.dashwise.diagnostics.OfferPipelineLogger
import com.example.dashwise.diagnostics.OfferPipelineStage
import com.example.dashwise.model.DeliveryPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfferPipelineLoggerTest {

    @Test
    fun releaseModeEmitsZeroLogs() {
        val captured = mutableListOf<String>()
        val logger = OfferPipelineLogger(
            isEnabled = false,
            sink = { _, msg, _ -> captured.add(msg) }
        )

        logger.logFailure(
            stage = OfferPipelineStage.PARSING,
            reason = "Missing payout",
            platform = DeliveryPlatform.DOORDASH,
            offerRef = "ORD-12AB",
            rawSnippet = "Deliver to: Jane Doe 1011 Cliffside Dr Chester, VA 23836"
        )
        logger.logStage(
            stage = OfferPipelineStage.OVERLAY,
            outcome = "SHOWN",
            platform = DeliveryPlatform.SHIPT
        )

        assertTrue("Release builds must emit zero pipeline logs", captured.isEmpty())
    }

    @Test
    fun debugModeFormatsStagePlatformOutcomeAndFailureFlag() {
        val captured = mutableListOf<Triple<String, String, Boolean>>()
        val logger = OfferPipelineLogger(
            isEnabled = true,
            sink = { tag, msg, isFailure -> captured.add(Triple(tag, msg, isFailure)) }
        )

        logger.logFailure(
            stage = OfferPipelineStage.OCR,
            reason = "OCR timed out",
            platform = DeliveryPlatform.DOORDASH,
            offerRef = "ORD-9F3C"
        )

        assertEquals(1, captured.size)
        val (tag, msg, isFailure) = captured.first()
        assertEquals(OfferPipelineLogger.TAG, tag)
        assertTrue(isFailure)
        assertTrue(msg.contains("stage=OCR"))
        assertTrue(msg.contains("outcome=FAIL"))
        assertTrue(msg.contains("platform=DOORDASH"))
        assertTrue(msg.contains("offer=ORD-9F3C"))
        assertTrue(msg.contains("reason=OCR timed out"))
    }

    @Test
    fun redactSensitiveTextRemovesAddressesCustomerNamesPhonesAndPinsWhileKeepingEconomics() {
        val sample = """
            $14.50 • 3.2 mi • 18 min • Score 86 • AUTO_ACCEPT • ORD-44AB
            Deliver to: Jane Doe
            1011 Cliffside Dr, Apt 4B
            Chester, VA 23836
            Lotus A
            Ciara J.
            Customer: John Smith
            Call (804) 555-0192
            PIN: 4821
            Deliver between 6 pm–7 pm
        """.trimIndent()

        val redacted = OfferPipelineLogger.redactSensitiveText(sample)

        // Sensitive PII must NEVER survive
        assertFalse(redacted.contains("Jane Doe"))
        assertFalse(redacted.contains("1011 Cliffside Dr"))
        assertFalse(redacted.contains("Apt 4B"))
        assertFalse(redacted.contains("Chester, VA 23836"))
        assertFalse(redacted.contains("Lotus A"))
        assertFalse(redacted.contains("Ciara J"))
        assertFalse(redacted.contains("John Smith"))
        assertFalse(redacted.contains("804"))
        assertFalse(redacted.contains("555-0192"))
        assertFalse(redacted.contains("4821"))

        // Useful diagnostic/economic metadata must stay intact
        assertTrue(redacted.contains("$14.50"))
        assertTrue(redacted.contains("3.2 mi"))
        assertTrue(redacted.contains("18 min"))
        assertTrue(redacted.contains("Score 86"))
        assertTrue(redacted.contains("AUTO_ACCEPT"))
        assertTrue(redacted.contains("ORD-44AB"))
        assertTrue(redacted.contains("Deliver between 6 pm–7 pm"))
        assertTrue(redacted.contains("[REDACTED_ADDR]"))
        assertTrue(redacted.contains("[REDACTED_CUSTOMER]"))
        assertTrue(redacted.contains("[REDACTED_NAME]"))
        assertTrue(redacted.contains("[REDACTED_PHONE]"))
        assertTrue(redacted.contains("[REDACTED_PIN]"))
    }
}
