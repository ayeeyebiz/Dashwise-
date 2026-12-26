package com.example.dashwise.capture

import com.example.dashwise.model.DeliveryPlatform

data class SimulatedOfferPreset(
    val id: String,
    val title: String,
    val subtitle: String,
    val platform: DeliveryPlatform,
    val rawOfferText: String,
    val isAddOn: Boolean = false
)

/**
 * Clearly labeled simulated test offers for safe offline verification in Test Mode.
 * Cannot perform any real actions on external delivery platforms.
 */
object SimulationScenarios {
    val presets: List<SimulatedOfferPreset> = listOf(
        SimulatedOfferPreset(
            id = "sim_excellent_single",
            title = "Excellent DoorDash Single",
            subtitle = "Chipotle • $14.50 • 3.2 mi • 18 min",
            platform = DeliveryPlatform.DOORDASH,
            rawOfferText = """
                DoorDash New Order
                Merchant: Chipotle Mexican Grill
                $14.50+ (Total will be higher)
                3.2 miles • 18 mins
                1 delivery • Leave at door
                Accept
                Decline
            """.trimIndent()
        ),
        SimulatedOfferPreset(
            id = "sim_poor_offer",
            title = "Low-Pay Long-Distance Offer",
            subtitle = "Wingstop • $4.25 • 8.6 mi • 32 min",
            platform = DeliveryPlatform.DOORDASH,
            rawOfferText = """
                DoorDash New Order
                Merchant: Wingstop
                $4.25
                8.6 miles • 32 mins
                1 delivery • Hand to customer
                Accept
                Decline
            """.trimIndent()
        ),
        SimulatedOfferPreset(
            id = "sim_stacked_two",
            title = "2-Customer Stacked Delivery",
            subtitle = "Panera Bread + Sweetgreen • $21.75 • 5.4 mi",
            platform = DeliveryPlatform.DOORDASH,
            rawOfferText = """
                DoorDash Stacked Order
                Merchant: Panera Bread + Sweetgreen
                $21.75
                5.4 miles • 28 mins
                2 pickups • 2 deliveries
                Drop-off 1: Alex M.
                Drop-off 2: Jordan K.
                Leave at door
                Accept
                Decline
            """.trimIndent()
        ),
        SimulatedOfferPreset(
            id = "sim_shopping",
            title = "Target Shop & Deliver",
            subtitle = "Target • $19.25 • 4.1 mi • 14 items (22 units)",
            platform = DeliveryPlatform.DOORDASH,
            rawOfferText = """
                DoorDash Shop & Deliver
                Merchant: Target
                $19.25
                4.1 miles • 34 mins
                14 items (22 units) • Red Card
                1 delivery • Leave at door
                Accept
                Decline
            """.trimIndent()
        ),
        SimulatedOfferPreset(
            id = "sim_addon_same_store",
            title = "Add-On Order (+$5.70 / +2.2 mi)",
            subtitle = "Add to your route • +6 min • +1 stop",
            platform = DeliveryPlatform.DOORDASH,
            rawOfferText = """
                Add to your route
                Merchant: Chipotle Mexican Grill
                +$5.70
                +2.2 miles • +6 mins
                1 delivery • Leave at door
                Accept
                Decline
            """.trimIndent(),
            isAddOn = true
        ),
        SimulatedOfferPreset(
            id = "sim_pin_delivery",
            title = "Customer PIN Required Offer",
            subtitle = "Sushi House • $13.00 • 3.8 mi • PIN required",
            platform = DeliveryPlatform.DOORDASH,
            rawOfferText = """
                DoorDash New Order
                Merchant: Sushi House
                $13.00
                3.8 miles • 20 mins
                1 delivery • Customer PIN required
                Accept
                Decline
            """.trimIndent()
        ),
        SimulatedOfferPreset(
            id = "sim_ocr_decimal_recovery",
            title = "OCR Missing Decimal Recovery",
            subtitle = "OCR reads '$1250' -> Recovers $12.50",
            platform = DeliveryPlatform.DOORDASH,
            rawOfferText = """
                DoorDash New Order
                Merchant: Chick-fil-A
                $1250
                3.5 miles • 17 mins
                1 delivery • Leave at door
                Accept
                Decline
            """.trimIndent()
        ),
        SimulatedOfferPreset(
            id = "sim_ubereats_adapter",
            title = "Uber Eats Offer Adapter",
            subtitle = "Shake Shack • $15.80 • 4.4 mi • 21 min",
            platform = DeliveryPlatform.UBER_EATS,
            rawOfferText = """
                Uber Eats Exclusive Delivery
                Merchant: Shake Shack
                $15.80
                4.4 mi • 21 min
                1 delivery
                Accept
            """.trimIndent()
        ),
        SimulatedOfferPreset(
            id = "sim_shipt_adapter",
            title = "Shipt Shopping Offer Adapter",
            subtitle = "Meijer • $24.50 • 5.0 mi • 18 items (26 units)",
            platform = DeliveryPlatform.SHIPT,
            rawOfferText = """
                Shipt Shop & Deliver
                Merchant: Meijer
                $24.50
                5.0 mi • 40 min
                18 items (26 units)
                Claim
            """.trimIndent()
        )
    )
}
