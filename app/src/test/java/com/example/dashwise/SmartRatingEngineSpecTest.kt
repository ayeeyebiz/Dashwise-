package com.example.dashwise

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.dashwise.addon.AddonOrderManager
import com.example.dashwise.data.DashWiseRepository
import com.example.dashwise.data.db.DashWiseDatabase
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.earnings.EarningsReconciliationEngine
import com.example.dashwise.lifecycle.DeliveryLifecycleEngine
import com.example.dashwise.model.AutomationDecisionAction
import com.example.dashwise.model.AutomationMode
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.RatingCategory
import com.example.dashwise.parser.OfferParser
import com.example.dashwise.rating.SmartRatingEngine
import com.example.dashwise.rating.SmartRatingInput
import com.example.dashwise.rules.RuleEvaluator
import com.example.dashwise.stacked.StackedOrderManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Exhaustive Step 23 regression suite validating every formula, ceiling, shopping protection,
 * automation safety guard, custom rating weight rebalance, Weekday/Weekend profile isolation,
 * gas price expense-only invariance, and Room v2 -> v3 upgrade migration for DashWise Smart Rating Engine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SmartRatingEngineSpecTest {

    private lateinit var context: Context
    private lateinit var db: DashWiseDatabase
    private lateinit var repository: DashWiseRepository

    private val engine = SmartRatingEngine()
    private val evaluator = RuleEvaluator()
    private val parser = OfferParser()
    private val earningsEngine = EarningsReconciliationEngine()
    private val stackedManager = StackedOrderManager(DeliveryLifecycleEngine())
    private val addonManager = AddonOrderManager(engine, stackedManager)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = DashWiseDatabase.buildInMemory(context)
        repository = DashWiseRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // 1. Exact Step 1 factory defaults & independent Weekday / Weekend profiles
    @Test
    fun spec01_factoryDefaultsAndWeekdayWeekendProfiles() = runTest {
        repository.ensureDefaultProfilesSeeded()
        val profiles = repository.allProfiles.first()
        assertEquals(2, profiles.size)
        val weekday = profiles.first { it.name == "Weekday" }
        val weekend = profiles.first { it.name == "Weekend" }

        assertTrue(weekday.isSelected)
        assertFalse(weekend.isSelected)

        listOf(weekday, weekend).forEach { p ->
            assertEquals(20.00, p.deliveryTargetHourly, 0.0001)
            assertEquals(2.00, p.deliveryTargetDollarsPerMile, 0.0001)
            assertEquals(5.0, p.deliveryIdealDistance, 0.0001)
            assertEquals(70.0, p.returnTravelAdjustmentPercent, 0.0001)
            assertEquals(25.0, p.returnTravelSpeedMph, 0.0001)
            assertEquals(22.0, p.vehicleMpg, 0.0001)
            assertEquals(3.41, p.gasPricePerGallon, 0.0001)
            assertEquals(7.00, p.fareBenchmark, 0.0001)
            assertEquals(70, p.deliveryMinSmartRating)
            assertEquals(80, p.autoAcceptMinScore)
            assertEquals(70, p.autoDeclineBelowScore)
            assertFalse(p.autoAcceptEnabled)
            assertFalse(p.autoDeclineEnabled)
            assertEquals(2.0, p.shoppingMinutesPerUniqueItem, 0.0001)
            assertEquals(0.5, p.shoppingMinutesPerAdditionalUnit, 0.0001)
            assertEquals(5.0, p.shoppingCheckoutMinutes, 0.0001)
            assertEquals(45, p.shoppingMaxDuration)
            assertTrue(p.quickShoppingProtectionEnabled)
            assertEquals(10, p.heavyItemPenaltyPoints)
            assertFalse(p.customRatingBalanceEnabled)
            assertNull(p.filterMinPayout)
            assertNull(p.filterMinEffectiveHourly)
            assertNull(p.filterMinEffectiveDpm)
            assertNull(p.filterMaxListedDistance)
            assertNull(p.filterMaxListedDuration)
            assertNull(p.filterMaxShoppingItems)
        }
    }

    // 2. Both rating weight groups always total 100 (factory & after arbitrary proportional rebalancing)
    @Test
    fun spec02_ratingWeightGroupsAlwaysTotal100() {
        val defaultDelivery = listOf(
            SmartRatingEngine.DEFAULT_DELIVERY_WEIGHT_HOURLY,
            SmartRatingEngine.DEFAULT_DELIVERY_WEIGHT_MILEAGE,
            SmartRatingEngine.DEFAULT_DELIVERY_WEIGHT_PAYOUT,
            SmartRatingEngine.DEFAULT_DELIVERY_WEIGHT_FUEL
        )
        val defaultShopping = listOf(
            SmartRatingEngine.DEFAULT_SHOPPING_WEIGHT_ITEMS,
            SmartRatingEngine.DEFAULT_SHOPPING_WEIGHT_HOURLY,
            SmartRatingEngine.DEFAULT_SHOPPING_WEIGHT_MILEAGE,
            SmartRatingEngine.DEFAULT_SHOPPING_WEIGHT_PAYOUT,
            SmartRatingEngine.DEFAULT_SHOPPING_WEIGHT_EFFICIENCY,
            SmartRatingEngine.DEFAULT_SHOPPING_WEIGHT_FUEL
        )
        assertEquals(100, defaultDelivery.sum())
        assertEquals(100, defaultShopping.sum())

        // Rebalance across multiple changes including edge cases 0 and 100
        for (newVal in listOf(0, 17, 50, 73, 100)) {
            val rebalancedDel = SmartRatingEngine.rebalanceWeights(defaultDelivery, 0, newVal)
            assertEquals(100, rebalancedDel.sum())
            assertEquals(newVal, rebalancedDel[0])
            assertTrue(rebalancedDel.all { it in 0..100 })

            val rebalancedShop = SmartRatingEngine.rebalanceWeights(defaultShopping, 2, newVal)
            assertEquals(100, rebalancedShop.sum())
            assertEquals(newVal, rebalancedShop[2])
            assertTrue(rebalancedShop.all { it in 0..100 })
        }
    }

    // 3. Return allowance of 0%, 70%, and 100% + auto-adjusting effective mileage target
    @Test
    fun spec03_returnAllowanceZeroSeventyAndHundredPercent() {
        val base = RuleProfileEntity(id = "p", name = "Test")

        val p0 = base.copy(returnTravelAdjustmentPercent = 0.0)
        val r0 = engine.evaluate(SmartRatingInput(10.0, 5.0, 20), p0)
        assertEquals(0.0, r0.returnMileage, 0.0001)
        assertEquals(5.0, r0.effectiveMileage, 0.0001)
        assertEquals(0.0, r0.returnMinutes, 0.0001)
        assertEquals(20.0, r0.effectiveMinutes, 0.0001)
        assertEquals(2.00, r0.effectiveMileageTarget, 0.0001)
        assertEquals(2.00, r0.dollarsPerMile, 0.0001)

        val p70 = base.copy(returnTravelAdjustmentPercent = 70.0)
        val r70 = engine.evaluate(SmartRatingInput(10.0, 5.0, 20), p70)
        assertEquals(3.5, r70.returnMileage, 0.0001)
        assertEquals(8.5, r70.effectiveMileage, 0.0001)
        assertEquals(8.4, r70.returnMinutes, 0.0001) // 3.5 / 25 * 60 = 8.4
        assertEquals(28.4, r70.effectiveMinutes, 0.0001)
        assertEquals(2.0 / 1.7, r70.effectiveMileageTarget, 0.00001) // ~1.17647
        assertEquals(10.0 / 8.5, r70.dollarsPerMile, 0.00001)
        assertEquals(1.0, r70.rawMileageAttainmentRatio, 0.0001)

        val p100 = base.copy(returnTravelAdjustmentPercent = 100.0)
        val r100 = engine.evaluate(SmartRatingInput(10.0, 5.0, 20), p100)
        assertEquals(5.0, r100.returnMileage, 0.0001)
        assertEquals(10.0, r100.effectiveMileage, 0.0001)
        assertEquals(12.0, r100.returnMinutes, 0.0001) // 5 / 25 * 60 = 12
        assertEquals(32.0, r100.effectiveMinutes, 0.0001)
        assertEquals(1.00, r100.effectiveMileageTarget, 0.0001)
    }

    // 4. Five-mile ideal distance and gradual distance penalties
    @Test
    fun spec04_idealDistanceAndGradualPenalties() {
        val cases = listOf(
            3.0 to 1.0,
            5.0 to 1.0,
            6.0 to 0.9,
            7.0 to 0.8,
            8.0 to 0.7,
            9.0 to 0.6,
            10.0 to 0.5,
            12.0 to 0.3,
            15.0 to 0.0,
            20.0 to 0.0
        )
        for ((miles, expectedFactor) in cases) {
            val res = engine.evaluate(SmartRatingInput(offeredPayout = miles * 2.5, listedMileage = miles, estimatedMinutes = 20))
            assertEquals("Distance factor mismatch at $miles mi", expectedFactor, res.distanceFactor, 0.0001)
        }
    }

    // 5. High-payout, long-distance offers receive appropriate distance/mileage penalties
    @Test
    fun spec05_highPayoutLongDistanceReceivesDistancePenalty() {
        val shortRun = engine.evaluate(SmartRatingInput(offeredPayout = 12.0, listedMileage = 4.0, estimatedMinutes = 15))
        val longRun = engine.evaluate(SmartRatingInput(offeredPayout = 36.0, listedMileage = 16.0, estimatedMinutes = 40))

        // At 16 miles (> 15 mi), distanceFactor == 0.0 -> mileage (40 pts) & fuel (5 pts) both yield 0 pts -> max 55 pts!
        assertEquals(0.0, longRun.distanceFactor, 0.0001)
        assertTrue("Short $12/4mi run (${shortRun.score}) should outscore 16mi long run (${longRun.score})", shortRun.score >= 95)
        assertTrue("16-mile run must lose mileage+fuel points (score=${longRun.score} <= 55)", longRun.score <= 55)
        assertFalse(longRun.passesSmartRules)
    }

    // 6. Low-payout, short-distance standalone delivery offers receive Step 12 payout ceilings (NOT add-ons/shopping)
    @Test
    fun spec06_lowPayoutShortDistanceCeilingsForStandaloneOnly() {
        val payoutCases = listOf(
            2.50 to 39,
            3.50 to 59,
            4.50 to 69,
            5.50 to 79,
            6.50 to 89
        )
        for ((pay, maxCap) in payoutCases) {
            val res = engine.evaluate(SmartRatingInput(offeredPayout = pay, listedMileage = 0.5, estimatedMinutes = 5))
            assertTrue("Standalone $$pay delivery (${res.score}) must be capped at $maxCap", res.score <= maxCap)
            assertTrue(res.appliedCeilings.any { it.label == "Delivery Payout Ceiling" && it.maxAllowedScore == maxCap })
        }

        // Same $5.50 / 0.5mi / 5m as an Add-On must NOT get the standalone delivery payout ceiling
        val addOnRes = engine.evaluate(SmartRatingInput(offeredPayout = 5.50, listedMileage = 0.5, estimatedMinutes = 5, isAddOn = true))
        assertFalse(addOnRes.appliedCeilings.any { it.label == "Delivery Payout Ceiling" })
        assertTrue("Add-on $5.50/0.5mi should score > 79 (got ${addOnRes.score})", addOnRes.score > 79)

        // Shopping order must NOT get standalone delivery payout ceiling
        val shopRes = engine.evaluate(
            SmartRatingInput(offeredPayout = 5.50, listedMileage = 0.5, estimatedMinutes = 8, isShopping = true, shoppingItemCount = 1, shoppingUnitCount = 1)
        )
        assertFalse(shopRes.appliedCeilings.any { it.label == "Delivery Payout Ceiling" })
    }

    // 7. Shopping order item-count protections (Quick Shopping Protection ceilings)
    @Test
    fun spec07_shoppingItemCountCeilings() {
        val cases = listOf(
            5 to 100,
            8 to 95,
            12 to 79,
            18 to 69,
            23 to 59,
            28 to 49
        )
        for ((items, cap) in cases) {
            val res = engine.evaluate(
                SmartRatingInput(
                    offeredPayout = 45.0,
                    listedMileage = 2.0,
                    estimatedMinutes = 30,
                    isShopping = true,
                    shoppingItemCount = items,
                    shoppingUnitCount = items,
                    platformDurationIncludesShopping = true
                )
            )
            assertTrue("Shopping order with $items items (${res.score}) must not exceed ceiling $cap", res.score <= cap)
        }
    }

    // 8. Shopping orders exceeding 45 minutes before return capped at 69 & fail acceptance rules (including mixed stacks)
    @Test
    fun spec08_shoppingOrdersOver45MinutesCapAt69AndFailAccept() {
        val longShop = engine.evaluate(
            SmartRatingInput(
                offeredPayout = 40.0,
                listedMileage = 2.0,
                estimatedMinutes = 48, // > 45m before return!
                isShopping = true,
                shoppingItemCount = 4,
                shoppingUnitCount = 4,
                platformDurationIncludesShopping = true
            )
        )
        assertTrue(longShop.exceededMaxShoppingDuration)
        assertTrue("Expected score <= 69, got ${longShop.score}", longShop.score <= 69)
        assertFalse(longShop.passesSmartRules)

        // Mixed stack uses separately identified shoppingTaskMinutes when available
        val mixedOk = engine.evaluate(
            SmartRatingInput(
                offeredPayout = 40.0,
                listedMileage = 3.0,
                estimatedMinutes = 52, // Full route 52m, but shopping task alone is 20m <= 45m
                isShopping = true,
                shoppingItemCount = 5,
                shoppingUnitCount = 5,
                platformDurationIncludesShopping = true,
                shoppingTaskMinutes = 20.0
            )
        )
        assertFalse(mixedOk.exceededMaxShoppingDuration)
        assertTrue("Mixed stack with 20m shopping task should pass (got ${mixedOk.score})", mixedOk.score >= 80)
    }

    // 9. Heavy-item 10-point penalty
    @Test
    fun spec09_heavyItemPenalty() {
        val normal = engine.evaluate(
            SmartRatingInput(offeredPayout = 25.0, listedMileage = 2.0, estimatedMinutes = 20, isShopping = true, shoppingItemCount = 4, shoppingUnitCount = 4, isHeavyItem = false)
        )
        val heavy = engine.evaluate(
            SmartRatingInput(offeredPayout = 25.0, listedMileage = 2.0, estimatedMinutes = 20, isShopping = true, shoppingItemCount = 4, shoppingUnitCount = 4, isHeavyItem = true)
        )
        assertEquals(10, heavy.heavyItemPenaltyApplied)
        assertEquals(normal.score - 10, heavy.score)

        // Parser also detects heavy-item cues
        val parsed = parser.parse("DoorDash Shop & Deliver\nMerchant: Target\n$18.00\n3.0 mi • 25 min\n4 items • Heavy item (case of water)\nAccept")
        assertTrue(parsed.isHeavyItem)
    }

    // 10. Multiple quantities of same item (5 unique, 10 total = 17.5m; missing units defaults to unique)
    @Test
    fun spec10_multipleQuantitiesShoppingTimeModel() {
        assertEquals(7.0, SmartRatingEngine.calculateShoppingMinutes(1, 1), 0.0001)
        assertEquals(11.0, SmartRatingEngine.calculateShoppingMinutes(3, 3), 0.0001)
        assertEquals(15.0, SmartRatingEngine.calculateShoppingMinutes(5, 5), 0.0001)
        assertEquals(17.5, SmartRatingEngine.calculateShoppingMinutes(5, 10), 0.0001) // 5 + 10 + 2.5
        assertEquals(25.0, SmartRatingEngine.calculateShoppingMinutes(10, 0), 0.0001) // missing total units -> unique count
        assertEquals(35.0, SmartRatingEngine.calculateShoppingMinutes(15, 15), 0.0001)
        assertEquals(45.0, SmartRatingEngine.calculateShoppingMinutes(20, 20), 0.0001)
    }

    // 11. No double-counting shopping duration
    @Test
    fun spec11_noDoubleCountingShoppingDuration() {
        // Platform already includes shopping (35m total) -> effective time = 35 + returnMinutes
        val included = engine.evaluate(
            SmartRatingInput(
                offeredPayout = 20.0,
                listedMileage = 3.0,
                estimatedMinutes = 35,
                isShopping = true,
                shoppingItemCount = 10,
                shoppingUnitCount = 10,
                platformDurationIncludesShopping = true
            )
        )
        val expectedReturnMin = (3.0 * 0.70) / 25.0 * 60.0 // 5.04m
        assertEquals(35.0 + expectedReturnMin, included.effectiveMinutes, 0.001)

        // Platform provides driving time only (10m driving) -> effective time = 10 + 25 (shopping) + returnMinutes
        val drivingOnly = engine.evaluate(
            SmartRatingInput(
                offeredPayout = 20.0,
                listedMileage = 3.0,
                estimatedMinutes = 10,
                isShopping = true,
                shoppingItemCount = 10,
                shoppingUnitCount = 10,
                platformDurationIncludesShopping = false
            )
        )
        assertEquals(10.0 + 25.0 + expectedReturnMin, drivingOnly.effectiveMinutes, 0.001)
    }

    // 12. Stacked delivery profitability (single return allowance, never multiplied by dropoff count)
    @Test
    fun spec12_stackedDeliverySingleReturnAllowance() {
        val stacked = engine.evaluate(
            SmartRatingInput(offeredPayout = 24.0, listedMileage = 5.0, estimatedMinutes = 28, pickupCount = 2, dropoffCount = 2)
        )
        // Return mileage = 5.0 * 0.70 = 3.5 mi (NOT 7.0 mi!), effective = 8.5 mi
        assertEquals(3.5, stacked.returnMileage, 0.0001)
        assertEquals(8.5, stacked.effectiveMileage, 0.0001)
        assertEquals(24.0 / 8.5, stacked.dollarsPerMile, 0.0001)
        assertTrue(stacked.passesSmartRules)
    }

    // 13. Add-on earnings reconciliation (combined route with single return allowance & no double count)
    @Test
    fun spec13_addOnReconciliationSingleReturnAndCombinedScore() {
        val parent = OfferEntity(
            id = "p1", anonymousOrderId = "ORD-P1", fingerprint = "fp_p1",
            platform = DeliveryPlatform.DOORDASH, merchantName = "Chipotle", merchantLocationId = "dd_chipotle",
            offeredPayout = 12.35, listedMileage = 5.7, estimatedMinutes = 22,
            smartRating = 75, ratingCategory = RatingCategory.GOOD,
            dollarsPerMile = 1.27, estimatedHourly = 23.0, estimatedExpense = 1.5, estimatedProfit = 10.85,
            status = OfferStatus.ACCEPTED, createdAt = System.currentTimeMillis()
        )
        val addOnParsed = parser.parse("Add to your route\nMerchant: Chipotle\n+$5.70\n+2.2 miles • +6 mins\n1 delivery", explicitAddOnHint = true)
        val eval = addonManager.evaluateIncrementalAddOn(parent, addOnParsed, null)

        assertEquals(18.05, eval.projectedCombinedPayout, 0.001)
        assertEquals(7.9, eval.projectedCombinedMileage, 0.001)
        assertEquals(28, eval.projectedCombinedMinutes)
        // Single return allowance applied once to combined 7.9 miles -> 7.9 * 1.7 = 13.43 effective miles
        assertEquals(7.9 * 0.70, eval.combinedRating.returnMileage, 0.001)
        assertEquals(7.9 * 1.70, eval.combinedRating.effectiveMileage, 0.001)
    }

    // 14. Missing / invalid mileage, payout, time, or shopping item count -> rating withheld, no auto action
    @Test
    fun spec14_missingOrInvalidInputsWithholdRating() {
        assertTrue(engine.evaluate(SmartRatingInput(0.0, 3.0, 15)).isRatingWithheld)
        assertTrue(engine.evaluate(SmartRatingInput(10.0, 0.0, 15)).isRatingWithheld)
        assertTrue(engine.evaluate(SmartRatingInput(10.0, 3.0, 0)).isRatingWithheld)

        val missingShopItems = engine.evaluate(
            SmartRatingInput(offeredPayout = 14.0, listedMileage = 3.0, estimatedMinutes = 25, isShopping = true, shoppingItemCount = 0)
        )
        assertTrue(missingShopItems.isRatingWithheld)
        assertFalse(missingShopItems.passesSmartRules)

        val profile = RuleProfileEntity(id = "p", name = "Test", autoAcceptEnabled = true, autoDeclineEnabled = true)
        val parsed = parser.parse("DoorDash Shop & Deliver\nMerchant: Target\n$14.00\n3.0 mi • 25 min\nAccept")
        val ruleRes = evaluator.evaluate(parsed, missingShopItems, profile, AutomationMode.FULL_AUTOMATION)
        assertEquals(AutomationDecisionAction.HOLD_FOR_VERIFICATION, ruleRes.recommendedAction)
    }

    // 15. No automatic action for ambiguous/manual-review offers (70-79), rejection overrides acceptance, hourly/mileage ceilings
    @Test
    fun spec15_automationSafetyManualReviewBandAndRejectionPriority() {
        val profile = RuleProfileEntity(
            id = "p",
            name = "Test",
            autoAcceptEnabled = true,
            autoDeclineEnabled = true
        )

        // Hourly < 85% of $20 ($17/hr) -> hourly ceiling <= 69 -> never passes Smart Rules
        val lowHourly = engine.evaluate(SmartRatingInput(offeredPayout = 9.0, listedMileage = 3.0, estimatedMinutes = 30), profile)
        assertTrue("Effective hourly ${lowHourly.estimatedHourly} < $17 must cap at <=69 (got ${lowHourly.score})", lowHourly.score <= 69)
        assertFalse(lowHourly.passesSmartRules)

        // Score in 70-79 range: NEVER auto-declined, NEVER auto-accepted -> Manual Review (NONE)
        val parsedMid = parser.parse("DoorDash New Order\nMerchant: Panera\n$7.50\n3.0 mi • 17 min\nAccept")
        val ratingMid = engine.evaluate(SmartRatingInput(offeredPayout = 7.50, listedMileage = 3.0, estimatedMinutes = 17), profile)
        // Verify manual review behavior with a synthetic 74 score passing Smart Rules
        val manualReviewRating = ratingMid.copy(score = 74, category = RatingCategory.GOOD, passesSmartRules = true, exceededMaxShoppingDuration = false)
        val evalMid = evaluator.evaluate(parsedMid, manualReviewRating, profile, AutomationMode.FULL_AUTOMATION)
        assertEquals(AutomationDecisionAction.NONE, evalMid.recommendedAction)
        assertEquals("Manual Review", evalMid.decisionLabel)

        // Rejection priority: high-scoring offer (95) violating an optional max distance filter MUST be declined, NOT accepted
        val strictDistProfile = profile.copy(filterMaxListedDistance = 3.0)
        val parsed4mi = parser.parse("DoorDash New Order\nMerchant: Chipotle\n$15.00\n4.0 mi • 15 min\nAccept")
        val rating95 = engine.evaluate(SmartRatingInput(15.00, 4.0, 15), strictDistProfile)
        assertTrue(rating95.score >= 90)
        val evalConflict = evaluator.evaluate(parsed4mi, rating95, strictDistProfile, AutomationMode.FULL_AUTOMATION)
        assertEquals(AutomationDecisionAction.AUTO_DECLINE, evalConflict.recommendedAction)
        assertFalse(evalConflict.passedAcceptRules)
        assertTrue(evalConflict.triggeredDeclineRule)

        // Unlinked Add-on stays in Manual Review even with Auto Accept enabled
        val parsedAddOn = parser.parse("Add to your route\nMerchant: Chipotle\n+$9.00\n+1.5 mi • +6 min\nAccept", explicitAddOnHint = true)
        val ratingAddOn = engine.evaluate(SmartRatingInput(9.00, 1.5, 6, isAddOn = true), profile)
        val evalAddOn = evaluator.evaluate(parsedAddOn, ratingAddOn, profile, AutomationMode.FULL_AUTOMATION, isReliablyLinkedAddOn = false)
        assertEquals(AutomationDecisionAction.NONE, evalAddOn.recommendedAction)
    }

    // 16. Switching between Weekday and Weekend profiles preserves history/earnings and keeps settings independent
    @Test
    fun spec16_switchingWeekdayWeekendPreservesHistoryAndIsolatesSettings() = runTest {
        repository.ensureDefaultProfilesSeeded()
        val profiles = repository.allProfiles.first()
        val weekday = profiles.first { it.name == "Weekday" }
        val weekend = profiles.first { it.name == "Weekend" }

        repository.upsertOffer(
            OfferEntity(
                id = "hist1", anonymousOrderId = "ORD-H1", fingerprint = "fp_h1",
                platform = DeliveryPlatform.DOORDASH, merchantName = "Chipotle", merchantLocationId = "dd_chipotle",
                offeredPayout = 14.00, listedMileage = 3.5, estimatedMinutes = 18,
                smartRating = 90, ratingCategory = RatingCategory.EXCELLENT,
                dollarsPerMile = 2.35, estimatedHourly = 35.0, estimatedExpense = 0.92, estimatedProfit = 13.08,
                status = OfferStatus.COMPLETED, createdAt = System.currentTimeMillis(), completedAt = System.currentTimeMillis()
            )
        )

        // Customize Weekend independently ($26/hr, Auto Accept 85)
        repository.saveProfile(weekend.copy(deliveryTargetHourly = 26.0, autoAcceptMinScore = 85))
        repository.selectProfile(weekend.id)

        val selected = repository.selectedProfile.first()!!
        assertEquals("Weekend", selected.name)
        assertEquals(26.0, selected.deliveryTargetHourly, 0.001)
        assertEquals(85, selected.autoAcceptMinScore)

        // Weekday must remain untouched at $20/hr, Auto Accept 80
        val weekdayReloaded = repository.allProfiles.first().first { it.id == weekday.id }
        assertEquals(20.0, weekdayReloaded.deliveryTargetHourly, 0.001)
        assertEquals(80, weekdayReloaded.autoAcceptMinScore)

        // Order history & earnings must remain untouched
        assertEquals(1, repository.getAllOffersSnapshot().size)
        assertEquals("hist1", repository.getAllOffersSnapshot().first().id)
    }

    // 17. Turning off Custom Rating Balance restores default weights without erasing saved weights, changing targets, or disabling ceilings
    @Test
    fun spec17_disablingCustomRatingBalancePreservesSavedWeightsAndKeepsCeilings() {
        val customEnabled = RuleProfileEntity(
            id = "p", name = "Weekday",
            deliveryTargetHourly = 24.0,
            customRatingBalanceEnabled = true,
            deliveryWeightHourly = 60,
            deliveryWeightMileage = 10,
            deliveryWeightPayout = 25,
            deliveryWeightFuel = 5
        )
        val customDisabled = customEnabled.copy(customRatingBalanceEnabled = false)

        // Saved custom weights & custom hourly target remain stored on profile
        assertEquals(60, customDisabled.deliveryWeightHourly)
        assertEquals(24.0, customDisabled.deliveryTargetHourly, 0.001)

        // Evaluate with custom disabled -> must use factory weights (35/40/20/5) while respecting $24/hr target & ceilings
        val resDisabled = engine.evaluate(SmartRatingInput(11.0, 5.5, 22), customDisabled)
        val defaultProfileSameTarget = RuleProfileEntity(id = "d", name = "Default", deliveryTargetHourly = 24.0)
        val resDefault = engine.evaluate(SmartRatingInput(11.0, 5.5, 22), defaultProfileSameTarget)
        assertEquals(resDefault.score, resDisabled.score)
        assertEquals(35, resDisabled.componentBreakdown.first { it.label == "Effective Hourly" }.maxPoints)
        assertEquals(40, resDisabled.componentBreakdown.first { it.label == "Mileage Efficiency" }.maxPoints)

        // Ceilings STILL apply when Custom Rating Balance is enabled too
        val lowPayCustom = engine.evaluate(SmartRatingInput(2.50, 0.5, 5), customEnabled)
        assertTrue("Delivery payout ceiling must still cap $2.50 at <=39 when custom balance is ON", lowPayCustom.score <= 39)
    }

    // 18. Changing gas price changes fuel expense reports & after-fuel hourly, NOT Smart Rating score
    @Test
    fun spec18_gasPriceChangesExpenseReportsNotSmartRatingScore() {
        val cheapGas = RuleProfileEntity(id = "g1", name = "Cheap", gasPricePerGallon = 2.20, vehicleMpg = 22.0)
        val expensiveGas = RuleProfileEntity(id = "g2", name = "Expensive", gasPricePerGallon = 6.60, vehicleMpg = 22.0)

        val input = SmartRatingInput(offeredPayout = 14.00, listedMileage = 4.0, estimatedMinutes = 20)
        val rCheap = engine.evaluate(input, cheapGas)
        val rExpensive = engine.evaluate(input, expensiveGas)

        assertEquals("Gas price must NOT alter Smart Rating score", rCheap.score, rExpensive.score)
        assertTrue("Higher gas price must increase estimated fuel expense", rExpensive.estimatedExpense > rCheap.estimatedExpense * 2.5)
        assertTrue("Higher gas price must lower after-fuel hourly earnings", rExpensive.effectiveHourlyAfterFuel < rCheap.effectiveHourlyAfterFuel)

        // Earnings report expense calculation reflects gas price change
        val now = System.currentTimeMillis()
        val completed = OfferEntity(
            id = "fuel1", anonymousOrderId = "ORD-F1", fingerprint = "fp_f1",
            platform = DeliveryPlatform.DOORDASH, merchantName = "Chipotle", merchantLocationId = "dd_chipotle",
            offeredPayout = 14.00, listedMileage = 4.0, estimatedMinutes = 20,
            smartRating = rCheap.score, ratingCategory = rCheap.category,
            dollarsPerMile = rCheap.dollarsPerMile, estimatedHourly = rCheap.estimatedHourly,
            estimatedExpense = rCheap.estimatedExpense, estimatedProfit = rCheap.estimatedProfit,
            status = OfferStatus.COMPLETED, createdAt = now, completedAt = now
        )
        val repCheap = earningsEngine.calculateReport(
            listOf(completed), emptyList(), now - 10_000, now + 10_000,
            gasPricePerGallon = 2.20, vehicleMpg = 22.0, returnTravelPercent = 70.0
        )
        val repExpensive = earningsEngine.calculateReport(
            listOf(completed), emptyList(), now - 10_000, now + 10_000,
            gasPricePerGallon = 6.60, vehicleMpg = 22.0, returnTravelPercent = 70.0
        )
        assertTrue(repExpensive.estimatedVehicleExpenses > repCheap.estimatedVehicleExpenses * 2.5)
        assertTrue(repExpensive.estimatedNetEarnings < repCheap.estimatedNetEarnings)
    }

    // 19. App upgrade MIGRATION_2_3 preserves all pre-existing offers and rule profiles without data loss
    @Test
    fun spec19_databaseMigration2To3PreservesExistingData() {
        val dbName = "migration_test_v2_v3.db"
        context.deleteDatabase(dbName)

        val helperConfig = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(2) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE offers (
                            id TEXT PRIMARY KEY NOT NULL,
                            anonymousOrderId TEXT NOT NULL,
                            fingerprint TEXT NOT NULL,
                            platform TEXT NOT NULL,
                            merchantName TEXT NOT NULL,
                            merchantLocationId TEXT NOT NULL,
                            offeredPayout REAL NOT NULL,
                            listedMileage REAL NOT NULL,
                            estimatedMinutes INTEGER NOT NULL,
                            smartRating INTEGER NOT NULL,
                            ratingCategory TEXT NOT NULL,
                            dollarsPerMile REAL NOT NULL,
                            estimatedHourly REAL NOT NULL,
                            estimatedExpense REAL NOT NULL,
                            estimatedProfit REAL NOT NULL,
                            status TEXT NOT NULL,
                            createdAt INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE rule_profiles (
                            id TEXT PRIMARY KEY NOT NULL,
                            name TEXT NOT NULL,
                            isSelected INTEGER NOT NULL,
                            useCustomRules INTEGER NOT NULL,
                            autoAcceptEnabled INTEGER NOT NULL,
                            autoDeclineEnabled INTEGER NOT NULL,
                            deliveryMinPayout REAL NOT NULL,
                            deliveryTargetDollarsPerMile REAL NOT NULL,
                            deliveryTargetHourly REAL NOT NULL,
                            deliveryIdealDistance REAL NOT NULL,
                            deliveryMaxDistance REAL NOT NULL,
                            deliveryIdealDuration INTEGER NOT NULL,
                            deliveryMaxDuration INTEGER NOT NULL,
                            deliveryMaxPickups INTEGER NOT NULL,
                            deliveryMaxDropoffs INTEGER NOT NULL,
                            deliveryMinSmartRating INTEGER NOT NULL,
                            vehicleExpensePerMile REAL NOT NULL,
                            returnTravelAdjustmentPercent REAL NOT NULL,
                            shoppingMinPayout REAL NOT NULL,
                            shoppingTargetHourly REAL NOT NULL,
                            shoppingTargetDollarsPerMile REAL NOT NULL,
                            shoppingIdealMileage REAL NOT NULL,
                            shoppingMaxMileage REAL NOT NULL,
                            shoppingIdealItemCount INTEGER NOT NULL,
                            shoppingMaxItemCount INTEGER NOT NULL,
                            shoppingMaxUnitCount INTEGER NOT NULL,
                            shoppingMaxDuration INTEGER NOT NULL,
                            createdAt INTEGER NOT NULL,
                            updatedAt INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        "INSERT INTO offers VALUES ('ord_v2', 'ORD-V2', 'fp_v2', 'DOORDASH', 'Chipotle', 'dd_chipotle', 14.50, 3.8, 19, 88, 'VERY_GOOD', 3.81, 45.7, 1.33, 13.17, 'COMPLETED', 1700000000000)"
                    )
                    db.execSQL(
                        "INSERT INTO rule_profiles VALUES ('prof_v2', 'Weekday', 1, 0, 0, 0, 7.0, 2.0, 20.0, 5.0, 15.0, 20, 60, 2, 2, 70, 0.35, 70.0, 7.0, 20.0, 2.0, 5.0, 15.0, 5, 30, 50, 45, 1700000000000, 1700000000000)"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(helperConfig)
        val sqliteDb = helper.writableDatabase
        DashWiseDatabase.MIGRATION_2_3.migrate(sqliteDb)

        sqliteDb.query("SELECT merchantName, offeredPayout, isHeavyItem FROM offers WHERE id = 'ord_v2'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Chipotle", c.getString(0))
            assertEquals(14.50, c.getDouble(1), 0.001)
            assertEquals(0, c.getInt(2))
        }
        sqliteDb.query(
            "SELECT name, vehicleMpg, gasPricePerGallon, autoAcceptMinScore, autoDeclineBelowScore, quickShoppingProtectionEnabled, deliveryWeightHourly, shoppingWeightItems, filterMinPayout FROM rule_profiles WHERE id = 'prof_v2'"
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Weekday", c.getString(0))
            assertEquals(22.0, c.getDouble(1), 0.001)
            assertEquals(3.41, c.getDouble(2), 0.001)
            assertEquals(80, c.getInt(3))
            assertEquals(70, c.getInt(4))
            assertEquals(1, c.getInt(5))
            assertEquals(35, c.getInt(6))
            assertEquals(35, c.getInt(7))
            assertTrue(c.isNull(8))
        }
        helper.close()
        context.deleteDatabase(dbName)
    }
}
