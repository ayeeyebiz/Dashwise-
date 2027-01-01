package com.example.dashwise

import com.example.dashwise.capture.CapturedControlNode
import com.example.dashwise.capture.CapturedScreenSnapshot
import com.example.dashwise.capture.DoorDashAdapter
import com.example.dashwise.capture.ShiptAdapter
import com.example.dashwise.capture.UberEatsAdapter
import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.diagnostics.OfferPipelineLogger
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.parser.OfferParser
import com.example.dashwise.rating.SmartRatingEngine
import com.example.dashwise.rating.SmartRatingInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic replay tests using anonymized captured offer screens across
 * DoorDash, Shipt, and Uber Eats (zero real customer names, addresses, or phone numbers).
 */
class OfferReplayTest {

    private val parser = OfferParser()
    private val ratingEngine = SmartRatingEngine()
    private val defaultProfile = RuleProfileEntity(
        id = "replay_default",
        name = "Default",
        useCustomRules = false
    )

    private val doorDashAdapter = DoorDashAdapter()
    private val shiptAdapter = ShiptAdapter()
    private val uberAdapter = UberEatsAdapter()

    private data class OfferReplayCase(
        val name: String,
        val platform: DeliveryPlatform,
        val snapshot: CapturedScreenSnapshot,
        val expectOfferScreen: Boolean,
        val expectAddOn: Boolean = false,
        val expectPayout: Double? = null,
        val expectMileage: Double? = null,
        val expectMinutes: Int? = null,
        val expectMerchantContains: String? = null,
        val expectDropoffs: Int? = null,
        val expectShopping: Boolean? = null,
        val expectShoppingItems: Int? = null,
        val mustRedactTokens: List<String> = emptyList()
    )

    private val replayFixtures: List<OfferReplayCase> = listOf(
        // 1. DoorDash single restaurant offer
        OfferReplayCase(
            name = "dd_single_restaurant_offer",
            platform = DeliveryPlatform.DOORDASH,
            snapshot = CapturedScreenSnapshot(
                packageName = "com.doordash.driverapp",
                screenText = """
                    Decline
                    $12.50
                    Guaranteed (incl. tips)
                    Chipotle Mexican Grill
                    3.4 mi total
                    Deliver by 5:35 PM
                    Accept
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("decline_btn", "Decline", true, true, 780, 140, 1020, 240, "com.doordash.driverapp"),
                    CapturedControlNode("accept_btn", "Accept", true, true, 60, 1980, 1020, 2130, "com.doordash.driverapp")
                )
            ),
            expectOfferScreen = true,
            expectPayout = 12.50,
            expectMileage = 3.4,
            expectMerchantContains = "Chipotle",
            expectDropoffs = 1,
            expectShopping = false
        ),
        // 2. DoorDash double Shop & Deliver stack (anonymized route)
        OfferReplayCase(
            name = "dd_double_shop_stack",
            platform = DeliveryPlatform.DOORDASH,
            snapshot = CapturedScreenSnapshot(
                packageName = "com.doordash.driverapp",
                screenText = """
                    Decline
                    $40.95
                    Guaranteed (incl. tips)
                    2 orders
                    Shop & Deliver
                    15 items
                    Food Lion
                    Wawa
                    7.4 mi total
                    Deliver by 7:45 PM
                    Accept
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("decline_btn", "Decline", true, true, 780, 140, 1020, 240, "com.doordash.driverapp"),
                    CapturedControlNode("accept_btn", "Accept", true, true, 60, 1980, 1020, 2130, "com.doordash.driverapp")
                )
            ),
            expectOfferScreen = true,
            expectPayout = 40.95,
            expectMileage = 7.4,
            expectMerchantContains = "Food Lion",
            expectDropoffs = 2,
            expectShopping = true,
            expectShoppingItems = 15
        ),
        // 3. DoorDash active in-progress route screen (must NOT trigger new offer recognition)
        OfferReplayCase(
            name = "dd_in_progress_route_not_offer",
            platform = DeliveryPlatform.DOORDASH,
            snapshot = CapturedScreenSnapshot(
                packageName = "com.doordash.driverapp",
                screenText = """
                    In progress
                    Food Lion Alcohol - Store001
                    Shop • 7:07 PM
                    Wawa Drive (0001)
                    Pickup • 7:12 PM
                    Customer A
                    Drop off • 7:21 PM
                    Customer B
                    Drop off • 7:29 PM
                    Pause after last stop
                """.trimIndent(),
                controls = emptyList()
            ),
            expectOfferScreen = false,
            mustRedactTokens = listOf("Customer A", "Customer B")
        ),
        // 4. DoorDash route add-on offer
        OfferReplayCase(
            name = "dd_route_addon_offer",
            platform = DeliveryPlatform.DOORDASH,
            snapshot = CapturedScreenSnapshot(
                packageName = "com.doordash.driverapp",
                screenText = """
                    Decline
                    Add to your route
                    +$5.70
                    +2.2 mi
                    +6 min
                    Subway
                    Accept
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("decline_btn", "Decline", true, true, 780, 140, 1020, 240, "com.doordash.driverapp"),
                    CapturedControlNode("accept_btn", "Accept", true, true, 60, 1980, 1020, 2130, "com.doordash.driverapp")
                )
            ),
            expectOfferScreen = true,
            expectAddOn = true,
            expectPayout = 5.70,
            expectMileage = 2.2,
            expectMinutes = 6,
            expectMerchantContains = "Subway"
        ),
        // 5. Shipt Shop & deliver detail card with synthetic node_* IDs and no "pay" keyword
        OfferReplayCase(
            name = "shipt_detail_card_no_pay_keyword",
            platform = DeliveryPlatform.SHIPT,
            snapshot = CapturedScreenSnapshot(
                packageName = "com.shipt.shopper",
                screenText = """
                    Shop & deliver
                    $7 plus $0 est tip
                    Promo pay included
                    Deliver 6 pm–7 pm
                    1 total item • 16 min est • 3.0 mi
                    Shop at:
                    Target - Sample
                    100 Sample Rd
                    Anytown, VA 20001
                    Deliver to:
                    Deliver between 6 pm–7 pm
                    200 Example Dr
                    Anytown, VA 20002
                    Claim order
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("node_14", "Claim order", true, true, 48, 2100, 1032, 2240, "com.shipt.shopper"),
                    CapturedControlNode("node_3", "Close", true, true, 40, 140, 160, 260, "com.shipt.shopper")
                )
            ),
            expectOfferScreen = true,
            expectPayout = 7.00,
            expectMileage = 3.0,
            expectMinutes = 16,
            expectMerchantContains = "Target",
            expectShopping = true,
            expectShoppingItems = 1,
            mustRedactTokens = listOf("100 Sample Rd", "Anytown, VA 20001", "200 Example Dr", "Anytown, VA 20002")
        ),
        // 6. Uber Eats Exclusive offer with background Today's earnings pill
        OfferReplayCase(
            name = "uber_exclusive_with_background_earnings",
            platform = DeliveryPlatform.UBER_EATS,
            snapshot = CapturedScreenSnapshot(
                packageName = "com.ubercab.driver",
                screenText = """
                    Today's earnings
                    $48.20
                    Exclusive
                    Delivery
                    $11.45
                    Includes expected tip
                    26 mins (5.4 mi) total
                    Chipotle Mexican Grill
                    Sample St & Oak Ave
                    Accept
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("ub_accept", "Accept", true, true, 60, 2020, 1020, 2170, "com.ubercab.driver")
                )
            ),
            expectOfferScreen = true,
            expectPayout = 11.45,
            expectMileage = 5.4,
            expectMinutes = 26,
            expectMerchantContains = "Chipotle",
            expectDropoffs = 1
        ),
        // 7. Uber Eats Trip Radar 2-leg offer
        OfferReplayCase(
            name = "uber_trip_radar_two_leg",
            platform = DeliveryPlatform.UBER_EATS,
            snapshot = CapturedScreenSnapshot(
                packageName = "com.ubercab.driver",
                screenText = """
                    Today's earnings
                    $32.10
                    Trip Radar
                    Delivery
                    $4.25
                    Includes expected tip
                    4 mins (0.8 mi)
                    19 mins (4.4 mi)
                    Wingstop
                    Main St & 2nd Ave
                    Match
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("node_42", "", true, true, 920, 1280, 1020, 1380, "com.ubercab.driver"),
                    CapturedControlNode("ub_match_btn", "Match", true, true, 60, 2000, 1020, 2140, "com.ubercab.driver")
                )
            ),
            expectOfferScreen = true,
            expectPayout = 4.25,
            expectMileage = 5.2,
            expectMinutes = 23,
            expectMerchantContains = "Wingstop"
        ),
        // 8. Uber Eats idle screen (must NOT trigger offer recognition)
        OfferReplayCase(
            name = "uber_idle_screen_not_offer",
            platform = DeliveryPlatform.UBER_EATS,
            snapshot = CapturedScreenSnapshot(
                packageName = "com.ubercab.driver",
                screenText = """
                    You're online
                    Finding trips
                    $42.50 today
                """.trimIndent(),
                controls = emptyList()
            ),
            expectOfferScreen = false
        ),
        // 9. Uber Eats Delivery with "Guaranteed (incl. tip)" and "I'm interested" (anonymized)
        OfferReplayCase(
            name = "uber_delivery_guaranteed_incl_tip_interested",
            platform = DeliveryPlatform.UBER_EATS,
            snapshot = CapturedScreenSnapshot(
                packageName = "com.ubercab.driver",
                screenText = """
                    Delivery
                    $7.05
                    Guaranteed (incl. tip)
                    29 min (11.4 mi) total
                    McDonald's® (000 Sample Cir)
                    Sample Dr & Other Dr, Anytown
                    I'm interested
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("ub_close", "X", true, true, 880, 1250, 1000, 1360, "com.ubercab.driver"),
                    CapturedControlNode("ub_interested", "I'm interested", true, true, 60, 2020, 1020, 2170, "com.ubercab.driver")
                )
            ),
            expectOfferScreen = true,
            expectPayout = 7.05,
            expectMileage = 11.4,
            expectMinutes = 29,
            expectMerchantContains = "McDonald's",
            expectDropoffs = 1,
            expectShopping = false
        ),
        // 10. Uber Eats Shop & Deliver Exclusive with "1 item (1 unit)" (anonymized)
        OfferReplayCase(
            name = "uber_shop_and_deliver_exclusive",
            platform = DeliveryPlatform.UBER_EATS,
            snapshot = CapturedScreenSnapshot(
                packageName = "com.ubercab.driver",
                screenText = """
                    Shop & Deliver
                    Exclusive
                    $7.08
                    Includes expected tip
                    1 item (1 unit)
                    32 min (11.2 mi) total
                    PetSmart (Sample Heights)
                    Sample St & Old Sample St, Anytown
                    Accept
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("ub_close", "X", true, true, 880, 1180, 1000, 1290, "com.ubercab.driver"),
                    CapturedControlNode("ub_accept", "Accept", true, true, 60, 2020, 1020, 2170, "com.ubercab.driver")
                )
            ),
            expectOfferScreen = true,
            expectPayout = 7.08,
            expectMileage = 11.2,
            expectMinutes = 32,
            expectMerchantContains = "PetSmart",
            expectDropoffs = 1,
            expectShopping = true,
            expectShoppingItems = 1
        )
    )

    private fun adapterFor(platform: DeliveryPlatform) = when (platform) {
        DeliveryPlatform.DOORDASH -> doorDashAdapter
        DeliveryPlatform.SHIPT -> shiptAdapter
        DeliveryPlatform.UBER_EATS -> uberAdapter
    }

    @Test
    fun replayAllAnonymizedOfferFixtures() {
        for (fixture in replayFixtures) {
            val adapter = adapterFor(fixture.platform)
            assertEquals(
                "[${fixture.name}] isOfferScreen mismatch",
                fixture.expectOfferScreen,
                adapter.isOfferScreen(fixture.snapshot)
            )

            if (fixture.platform == DeliveryPlatform.UBER_EATS) {
                assertFalse("Uber adapter must disable auto-accept", uberAdapter.supportsAutoAccept)
                assertFalse("Uber adapter must disable auto-decline", uberAdapter.supportsAutoDecline)
                assertFalse("Uber platform must disable auto-tap", DeliveryPlatform.UBER_EATS.supportsAutoTap)
            }

            if (fixture.platform == DeliveryPlatform.SHIPT && fixture.expectOfferScreen) {
                assertFalse(
                    "[${fixture.name}] Shipt detail card with synthetic node_* IDs must not be treated as confirmation dialog",
                    shiptAdapter.isAcceptConfirmationDialog(fixture.snapshot)
                )
            }

            if (fixture.expectOfferScreen) {
                assertEquals(
                    "[${fixture.name}] isAddOnScreen mismatch",
                    fixture.expectAddOn,
                    adapter.isAddOnScreen(fixture.snapshot)
                )
                val parsed = adapter.parseOffer(fixture.snapshot, parser)
                fixture.expectPayout?.let { expected ->
                    assertNotNull("[${fixture.name}] payout was null", parsed.offeredPayout)
                    assertEquals("[${fixture.name}] payout mismatch", expected, parsed.offeredPayout!!, 0.01)
                }
                fixture.expectMileage?.let { expected ->
                    assertNotNull("[${fixture.name}] mileage was null", parsed.listedMileage)
                    assertEquals("[${fixture.name}] mileage mismatch", expected, parsed.listedMileage!!, 0.05)
                }
                fixture.expectMinutes?.let { expected ->
                    assertEquals("[${fixture.name}] minutes mismatch", expected, parsed.estimatedMinutes)
                }
                fixture.expectMerchantContains?.let { expected ->
                    assertTrue(
                        "[${fixture.name}] expected merchant containing '$expected' but got '${parsed.merchantName}'",
                        parsed.merchantName.contains(expected, ignoreCase = true)
                    )
                }
                fixture.expectDropoffs?.let { expected ->
                    assertEquals("[${fixture.name}] dropoff count mismatch", expected, parsed.dropoffCount)
                }
                fixture.expectShopping?.let { expected ->
                    assertEquals("[${fixture.name}] isShopping mismatch", expected, parsed.isShopping)
                }
                fixture.expectShoppingItems?.let { expected ->
                    assertEquals("[${fixture.name}] shoppingItemCount mismatch", expected, parsed.shoppingItemCount)
                }

                // Deterministic Smart Rating check for valid economics
                if (parsed.isEconomicsValid && parsed.offeredPayout != null && parsed.listedMileage != null) {
                    val rating = ratingEngine.evaluate(
                        input = SmartRatingInput(
                            offeredPayout = parsed.offeredPayout!!,
                            listedMileage = parsed.listedMileage!!,
                            estimatedMinutes = parsed.estimatedMinutes,
                            pickupCount = parsed.pickupCount,
                            dropoffCount = parsed.dropoffCount,
                            isShopping = parsed.isShopping,
                            shoppingItemCount = parsed.shoppingItemCount,
                            shoppingUnitCount = parsed.shoppingUnitCount,
                            isAddOn = parsed.isAddOn,
                            platformDurationIncludesShopping = parsed.hasExplicitDuration
                        ),
                        profile = defaultProfile
                    )
                    assertTrue("[${fixture.name}] score must be 0..100", rating.score in 0..100)
                    assertFalse("[${fixture.name}] rating should not be withheld", rating.isRatingWithheld)
                }
            }

            // Verify PII redaction across fixtures that contain synthetic customer/address placeholders
            if (fixture.mustRedactTokens.isNotEmpty()) {
                val redacted = OfferPipelineLogger.redactSensitiveText(fixture.snapshot.screenText)
                for (token in fixture.mustRedactTokens) {
                    assertFalse(
                        "[${fixture.name}] redacted output leaked '$token': $redacted",
                        redacted.contains(token, ignoreCase = true)
                    )
                }
            }
        }
    }
}
