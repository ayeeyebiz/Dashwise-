package com.example.dashwise

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.dashwise.addon.AddonOrderManager
import com.example.dashwise.automation.AutomationState
import com.example.dashwise.automation.AutomationStateMachine
import com.example.dashwise.automation.PlatformActionBridge
import com.example.dashwise.capture.CapturedControlNode
import com.example.dashwise.capture.CapturedScreenSnapshot
import com.example.dashwise.capture.DoorDashAdapter
import com.example.dashwise.capture.OfferSoundAlertManager
import com.example.dashwise.capture.PlatformAdapterRegistry
import com.example.dashwise.capture.ShiptAdapter
import com.example.dashwise.data.DashWiseRepository
import com.example.dashwise.data.SettingsDataStore
import com.example.dashwise.data.db.DashWiseDatabase
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.diagnostics.PerformanceMonitor
import com.example.dashwise.earnings.EarningsReconciliationEngine
import com.example.dashwise.intelligence.AdaptiveIntelligenceEngine
import com.example.dashwise.lifecycle.CompletionEvidence
import com.example.dashwise.lifecycle.CompletionEvidenceKind
import com.example.dashwise.lifecycle.DeliveryLifecycleEngine
import com.example.dashwise.model.AutomationDecisionAction
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.DeliveryWorkflowType
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.RatingCategory
import com.example.dashwise.model.StopStatus
import com.example.dashwise.ocr.MlKitOcrEngine
import com.example.dashwise.ocr.OcrResult
import com.example.dashwise.ocr.TextRecognitionBackend
import com.example.dashwise.parser.OfferParser
import com.example.dashwise.rating.SmartRatingEngine
import com.example.dashwise.rating.SmartRatingInput
import com.example.dashwise.rules.RuleEvaluator
import com.example.dashwise.services.FloatingOfferOverlayManager
import com.example.dashwise.services.LiveAutomationCoordinator
import com.example.dashwise.stacked.StackedOrderManager
import kotlinx.coroutines.delay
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
 * Complete 30-case automated regression suite covering DashWise offer parsing, OCR recovery,
 * Smart Rating, automation state machine, stacked/add-on lifecycles, earnings reconciliation,
 * safe history clearing, and Room database upgrade migration preservation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DashWiseRegressionTest {

    private lateinit var context: Context
    private lateinit var db: DashWiseDatabase
    private lateinit var repository: DashWiseRepository

    private val parser = OfferParser()
    private val ratingEngine = SmartRatingEngine()
    private val lifecycleEngine = DeliveryLifecycleEngine()
    private val stackedManager = StackedOrderManager(lifecycleEngine)
    private val addonManager = AddonOrderManager(ratingEngine, stackedManager)
    private val earningsEngine = EarningsReconciliationEngine()
    private val daiEngine = AdaptiveIntelligenceEngine()
    private val doorDashAdapter = DoorDashAdapter()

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

    private fun buildOfferEntity(
        id: String,
        merchant: String,
        payout: Double,
        miles: Double,
        minutes: Int = 20,
        pickups: Int = 1,
        dropoffs: Int = 1,
        isShopping: Boolean = false,
        shoppingItems: Int = 0,
        shoppingUnits: Int = 0,
        isStacked: Boolean = dropoffs > 1,
        isAddOn: Boolean = false,
        isMixedStack: Boolean = false,
        status: OfferStatus = OfferStatus.ACCEPTED,
        workflowType: DeliveryWorkflowType = DeliveryWorkflowType.STANDARD,
        fingerprint: String = "fp_$id",
        createdAt: Long = System.currentTimeMillis()
    ): OfferEntity {
        val rated = ratingEngine.evaluate(
            SmartRatingInput(
                offeredPayout = payout,
                listedMileage = miles,
                estimatedMinutes = minutes,
                pickupCount = pickups,
                dropoffCount = dropoffs,
                isShopping = isShopping,
                shoppingItemCount = shoppingItems,
                shoppingUnitCount = shoppingUnits,
                isAddOn = isAddOn
            )
        )
        return OfferEntity(
            id = id,
            anonymousOrderId = "ORD-${id.takeLast(4).uppercase()}",
            fingerprint = fingerprint,
            platform = DeliveryPlatform.DOORDASH,
            merchantName = merchant,
            merchantLocationId = "doordash_${merchant.lowercase().replace(" ", "_")}",
            offeredPayout = payout,
            listedMileage = miles,
            estimatedMinutes = minutes,
            pickupCount = pickups,
            dropoffCount = dropoffs,
            isShopping = isShopping,
            shoppingItemCount = shoppingItems,
            shoppingUnitCount = shoppingUnits,
            isStacked = isStacked,
            isAddOn = isAddOn,
            isMixedStack = isMixedStack,
            smartRating = rated.score,
            ratingCategory = rated.category,
            dollarsPerMile = rated.dollarsPerMile,
            estimatedHourly = rated.estimatedHourly,
            estimatedExpense = rated.estimatedExpense,
            estimatedProfit = rated.estimatedProfit,
            status = status,
            workflowType = workflowType,
            createdAt = createdAt
        )
    }

    // 1. Normal single delivery
    @Test
    fun test01_normalSingleDelivery() {
        val raw = """
            DoorDash New Order
            Merchant: Chipotle
            $13.50
            4.0 miles • 18 mins
            1 delivery • Leave at door
            Accept
            Decline
        """.trimIndent()
        val parsed = parser.parse(raw)
        assertTrue(parsed.isEconomicsValid)
        assertEquals("Chipotle", parsed.merchantName)
        assertEquals(13.50, parsed.offeredPayout!!, 0.001)
        assertEquals(4.0, parsed.listedMileage!!, 0.001)
        assertEquals(1, parsed.dropoffCount)
        assertFalse(parsed.isStacked)

        val rating = ratingEngine.evaluate(
            SmartRatingInput(parsed.offeredPayout!!, parsed.listedMileage!!, parsed.estimatedMinutes)
        )
        assertTrue("Expected high score for $13.50/4mi/18m, got ${rating.score}", rating.score >= 85)
    }

    // 2. Two-customer stacked delivery
    @Test
    fun test02_twoCustomerStackedDelivery() {
        val raw = """
            DoorDash Stacked Order
            Merchant: Panera Bread + Sweetgreen
            $22.00
            5.5 miles • 28 mins
            2 pickups • 2 deliveries
            Accept
            Decline
        """.trimIndent()
        val parsed = parser.parse(raw)
        assertTrue(parsed.isStacked)
        assertEquals(2, parsed.pickupCount)
        assertEquals(2, parsed.dropoffCount)

        val parent = buildOfferEntity("stack2", parsed.merchantName, 22.00, 5.5, 28, 2, 2)
        val stops = stackedManager.createInitialStopsForSession(parent, parsed.stopMerchants, parsed.customerLabels)
        assertEquals(2, stops.size)
        assertEquals("0/2 completed", stackedManager.computeProgress(stops).progressText)

        val after1 = stackedManager.markStopDelivered(
            parent, stops, stops[0].id,
            CompletionEvidence(CompletionEvidenceKind.DROPOFF_PHOTO_CORROBORATED, corroboratedByPlatformCompletion = true, evidenceKey = "ev_1")
        )
        assertEquals("1/2 completed", after1.progress.progressText)
        assertFalse(after1.updatedParent.status.isCompletedOrReconciled())

        val after2 = stackedManager.markStopDelivered(
            after1.updatedParent, after1.updatedStops, after1.updatedStops[1].id,
            CompletionEvidence(CompletionEvidenceKind.DROPOFF_PHOTO_CORROBORATED, corroboratedByPlatformCompletion = true, evidenceKey = "ev_2")
        )
        assertEquals("2/2 completed", after2.progress.progressText)
        assertEquals(OfferStatus.COMPLETED, after2.updatedParent.status)
    }

    // 3. Three-customer delivery session
    @Test
    fun test03_threeCustomerDeliverySession() {
        val parent = buildOfferEntity("stack3", "Multi Merchant", 29.50, 7.8, 38, 2, 3)
        val stops = stackedManager.createInitialStopsForSession(
            parent,
            listOf("Chipotle", "Sweetgreen", "Sweetgreen"),
            listOf("Customer 1", "Customer 2", "Customer 3")
        )
        assertEquals(3, stops.size)

        val s1 = stackedManager.markStopDelivered(parent, stops, stops[0].id, CompletionEvidence(CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED, true, evidenceKey = "c1"))
        val s2 = stackedManager.markStopDelivered(s1.updatedParent, s1.updatedStops, s1.updatedStops[1].id, CompletionEvidence(CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED, true, evidenceKey = "c2"))
        assertEquals("2/3 completed", s2.progress.progressText)
        assertNotEquals(OfferStatus.COMPLETED, s2.updatedParent.status)

        val s3 = stackedManager.markStopDelivered(s2.updatedParent, s2.updatedStops, s2.updatedStops[2].id, CompletionEvidence(CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED, true, evidenceKey = "c3"))
        assertEquals("3/3 completed", s3.progress.progressText)
        assertEquals(OfferStatus.COMPLETED, s3.updatedParent.status)
    }

    // 4. Same-store add-on
    @Test
    fun test04_sameStoreAddOn() {
        val parent = buildOfferEntity("orig1", "Chipotle", 12.35, 5.7, 22, 1, 1)
        val existingStops = stackedManager.createInitialStopsForSession(parent, listOf("Chipotle"), listOf("Customer 1"))

        val addOnParsed = parser.parse("Add to your route\nMerchant: Chipotle\n+$5.70\n+2.2 miles • +6 mins\n1 delivery", explicitAddOnHint = true)
        assertTrue(addOnParsed.isAddOn)

        val eval = addonManager.evaluateIncrementalAddOn(parent, addOnParsed, null)
        assertTrue(eval.isSameStore)
        assertEquals(18.05, eval.projectedCombinedPayout, 0.001)
        assertEquals(7.9, eval.projectedCombinedMileage, 0.001)
        assertEquals(2, eval.projectedCombinedDropoffs)

        val addOnEntity = buildOfferEntity("addon1", "Chipotle", 5.70, 2.2, 6, 1, 1, isAddOn = true)
        val accepted = addonManager.acceptAddOn(parent, existingStops, addOnEntity, null)
        assertEquals(18.05, accepted.updatedParentSession.offeredPayout, 0.001)
        assertEquals(7.9, accepted.updatedParentSession.listedMileage, 0.001)
        assertEquals(1, accepted.updatedParentSession.pickupCount) // Same store stays 1 pickup
        assertEquals(2, accepted.updatedParentSession.dropoffCount)
        assertEquals(parent.id, accepted.linkedAddOnRecord.parentSessionId)

        // Verify EarningsReconciliationEngine does NOT double-count linked add-on!
        val completedParent = accepted.updatedParentSession.copy(status = OfferStatus.COMPLETED, completedAt = System.currentTimeMillis())
        val report = earningsEngine.calculateReport(
            listOf(completedParent, accepted.linkedAddOnRecord),
            emptyList(),
            0L,
            Long.MAX_VALUE
        )
        assertEquals(18.05, report.grossEarnings, 0.001)
        assertEquals(7.9, report.totalMileage, 0.001)
    }

    // 5. Different-store add-on
    @Test
    fun test05_differentStoreAddOn() {
        val parent = buildOfferEntity("orig2", "Chipotle", 11.00, 4.0, 18, 1, 1)
        val existingStops = stackedManager.createInitialStopsForSession(parent, listOf("Chipotle"), listOf("Customer 1"))
        val addOnEntity = buildOfferEntity("addon2", "Cold Stone", 7.25, 1.8, 8, 1, 1, isAddOn = true)

        val accepted = addonManager.acceptAddOn(parent, existingStops, addOnEntity, null)
        assertEquals("Chipotle + Cold Stone", accepted.updatedParentSession.merchantName)
        assertEquals(2, accepted.updatedParentSession.pickupCount)
        assertEquals(2, accepted.updatedParentSession.dropoffCount)
        assertEquals(18.25, accepted.updatedParentSession.offeredPayout, 0.001)
        assertEquals(1, accepted.newChildStops.size)
        assertEquals("Cold Stone", accepted.newChildStops[0].merchantName)
    }

    // 6. Shopping order with items and units
    @Test
    fun test06_shoppingOrderWithItemsAndUnits() {
        val raw = """
            DoorDash Shop & Deliver
            Merchant: Target
            $21.50
            3.8 miles • 35 mins
            14 items (22 units) • Red Card
            Accept
        """.trimIndent()
        val parsed = parser.parse(raw)
        assertTrue(parsed.isShopping)
        assertEquals(14, parsed.shoppingItemCount)
        assertEquals(22, parsed.shoppingUnitCount)
        assertEquals(DeliveryWorkflowType.SHOPPING_CHECKOUT, parsed.workflowType)
    }

    // 7. Mixed shopping and restaurant stack
    @Test
    fun test07_mixedShoppingAndRestaurantStack() {
        val raw = """
            DoorDash Stacked Order
            Merchant: Target + Chipotle
            $26.50
            5.2 miles • 40 mins
            2 pickups • 2 deliveries
            Shop & Deliver • 8 items (10 units)
            Accept
        """.trimIndent()
        val parsed = parser.parse(raw)
        assertTrue(parsed.isStacked)
        assertTrue(parsed.isMixedStack)
        assertEquals(2, parsed.dropoffCount)

        val parent = buildOfferEntity("mixed1", parsed.merchantName, 26.50, 5.2, 40, 2, 2, isShopping = true, shoppingItems = 8, isStacked = true, isMixedStack = true)
        val stops = stackedManager.createInitialStopsForSession(parent, parsed.stopMerchants, parsed.customerLabels, isMixedShoppingAndRestaurant = true)
        assertEquals(2, stops.size)
        assertTrue(stops.any { it.isShoppingStop })
        assertTrue(stops.any { !it.isShoppingStop })
    }

    // 8. Missing decimal recovery
    @Test
    fun test08_missingDecimalRecovery() {
        val raw = """
            DoorDash New Order
            Merchant: Chick-fil-A
            $1250
            3.4 miles • 16 mins
            Accept
        """.trimIndent()
        val parsed = parser.parse(raw)
        assertTrue(parsed.recoveredOcrDecimal)
        assertTrue(parsed.isEconomicsValid)
        assertEquals(12.50, parsed.offeredPayout!!, 0.001)
    }

    // 9. Incorrect OCR mileage
    @Test
    fun test09_incorrectOcrMileageHold() {
        val raw = """
            DoorDash New Order
            Merchant: Burger King
            $11.00
            450.0 miles • 20 mins
            Accept
        """.trimIndent()
        val parsed = parser.parse(raw)
        assertNull(parsed.listedMileage)
        assertNotNull(parsed.mileageHoldReason)
        assertFalse(parsed.isEconomicsValid)
    }

    // 10. Missing customer drop-off labels
    @Test
    fun test10_missingCustomerDropOffLabelsFallback() {
        val raw = """
            DoorDash Stacked Order
            Merchant: Taco Bell
            $16.00
            4.5 miles • 24 mins
            2 deliveries
            Accept
        """.trimIndent()
        val parsed = parser.parse(raw)
        assertEquals(listOf("Customer 1", "Customer 2"), parsed.customerLabels)
    }

    // 11. Missing accessibility controls
    @Test
    fun test11_missingAccessibilityControls() = runTest {
        val raw = "DoorDash New Order\nMerchant: Chipotle\n$15.00\n3.0 miles\nAccept"
        val parsed = parser.parse(raw)
        val machine = AutomationStateMachine(cancellationIntervalMs = 0L, declineVerificationIntervalMs = 0L)
        val bridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot() = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = raw,
                controls = emptyList() // Missing Accept/Decline controls
            )
            override suspend fun dispatchTap(control: CapturedControlNode) = true
        }
        val res = machine.executeDecision(
            offerId = "o11",
            expectedFingerprint = parsed.fingerprint,
            action = AutomationDecisionAction.AUTO_ACCEPT,
            adapter = doorDashAdapter,
            bridge = bridge,
            extractFingerprint = { parser.parse(it.screenText).fingerprint }
        )
        assertEquals(AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW, res.finalState)
        assertEquals(OfferStatus.NEEDS_REVIEW, res.resultingOfferStatus)
        assertEquals(0, res.dispatchCount)
    }

    // 12. Duplicate offer recognition
    @Test
    fun test12_duplicateOfferRecognition() = runTest {
        val raw = "DoorDash New Order\nMerchant: Wendy's\n$10.50\n3.1 miles\nAccept"
        val parsed1 = parser.parse(raw)
        val parsed2 = parser.parse(raw)
        assertEquals(parsed1.fingerprint, parsed2.fingerprint)

        val now = System.currentTimeMillis()
        val offer = buildOfferEntity("dup1", parsed1.merchantName, 10.50, 3.1, fingerprint = parsed1.fingerprint, createdAt = now)
        repository.upsertOffer(offer)

        val found = repository.findRecentDuplicateOffer(parsed2.fingerprint, windowMs = 30_000L, now = now + 2_000L)
        assertNotNull(found)
        assertEquals("dup1", found!!.id)
    }

    // 13. Incoming offer replacing an earlier offer
    @Test
    fun test13_incomingOfferReplacingEarlierOfferPreventsStaleAction() = runTest {
        val earlierRaw = "DoorDash New Order\nMerchant: Chipotle\n$14.00\n3.0 miles\nAccept"
        val newerRaw = "DoorDash New Order\nMerchant: Wingstop\n$4.00\n9.5 miles\nAccept"
        val earlierParsed = parser.parse(earlierRaw)

        val machine = AutomationStateMachine(cancellationIntervalMs = 0L, declineVerificationIntervalMs = 0L)
        val bridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot() = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = newerRaw, // Screen replaced by a different offer before tap!
                controls = listOf(CapturedControlNode("accept", "Accept", true, true))
            )
            override suspend fun dispatchTap(control: CapturedControlNode) = true
        }
        val res = machine.executeDecision(
            offerId = "o13",
            expectedFingerprint = earlierParsed.fingerprint,
            action = AutomationDecisionAction.AUTO_ACCEPT,
            adapter = doorDashAdapter,
            bridge = bridge,
            extractFingerprint = { parser.parse(it.screenText).fingerprint }
        )
        assertEquals(AutomationState.FAILED_STALE_OR_EXPIRED, res.finalState)
        assertEquals(0, res.dispatchCount)
    }

    // 14. Automatic acceptance
    @Test
    fun test14_automaticAcceptanceVerified() = runTest {
        val raw = "DoorDash New Order\nMerchant: Chipotle\n$15.00\n3.0 miles\nAccept"
        val parsed = parser.parse(raw)
        var step = 0
        val bridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot {
                return if (step == 0) {
                    CapturedScreenSnapshot(
                        packageName = DeliveryPlatform.DOORDASH.packageName,
                        screenText = raw,
                        controls = listOf(CapturedControlNode("btn_accept", "Accept", true, true))
                    )
                } else {
                    CapturedScreenSnapshot(
                        packageName = DeliveryPlatform.DOORDASH.packageName,
                        screenText = "Directions • Arrived at store • Pickup by 12:30",
                        controls = emptyList()
                    )
                }
            }
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                step++
                return true
            }
        }
        val machine = AutomationStateMachine(cancellationIntervalMs = 0L, declineVerificationIntervalMs = 0L)
        val res = machine.executeDecision(
            offerId = "o14",
            expectedFingerprint = parsed.fingerprint,
            action = AutomationDecisionAction.AUTO_ACCEPT,
            adapter = doorDashAdapter,
            bridge = bridge,
            extractFingerprint = { parser.parse(it.screenText).fingerprint }
        )
        assertEquals(AutomationState.VERIFIED_ACCEPTED, res.finalState)
        assertEquals(OfferStatus.ACCEPTED, res.resultingOfferStatus)
        assertEquals(1, res.dispatchCount)
        assertNotNull(res.nativeTapDispatchedAt)
        assertNotNull(res.outcomeVerifiedAt)
    }

    // 15. Automatic decline with confirmation + dual foreground checks
    @Test
    fun test15_automaticDeclineWithConfirmationAndDualChecks() = runTest {
        val raw = "DoorDash New Order\nMerchant: Wingstop\n$3.50\n9.0 miles\nDecline"
        val parsed = parser.parse(raw)
        var readIdx = 0
        val snapshots = listOf(
            CapturedScreenSnapshot(
                DeliveryPlatform.DOORDASH.packageName, raw,
                listOf(CapturedControlNode("btn_decline", "Decline", true, true))
            ),
            CapturedScreenSnapshot(
                DeliveryPlatform.DOORDASH.packageName,
                "Are you sure you want to decline this order?",
                listOf(CapturedControlNode("confirm_decline", "Decline Order", true, true))
            ),
            CapturedScreenSnapshot(DeliveryPlatform.DOORDASH.packageName, "Looking for orders...", emptyList()),
            CapturedScreenSnapshot(DeliveryPlatform.DOORDASH.packageName, "Looking for orders...", emptyList())
        )
        val bridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot() = snapshots[readIdx++.coerceAtMost(snapshots.lastIndex)]
            override suspend fun dispatchTap(control: CapturedControlNode) = true
        }
        val machine = AutomationStateMachine(cancellationIntervalMs = 0L, declineVerificationIntervalMs = 10L)
        val res = machine.executeDecision(
            offerId = "o15",
            expectedFingerprint = parsed.fingerprint,
            action = AutomationDecisionAction.AUTO_DECLINE,
            adapter = doorDashAdapter,
            bridge = bridge,
            requireDeclineConfirmation = true,
            extractFingerprint = { parser.parse(it.screenText).fingerprint }
        )
        assertEquals(AutomationState.VERIFIED_DECLINED, res.finalState)
        assertEquals(OfferStatus.DECLINED, res.resultingOfferStatus)
        assertEquals(2, res.dispatchCount) // Decline + Confirmation, dispatched once each
        assertNotNull(res.confirmationDispatchedAt)
        assertNotNull(res.outcomeVerifiedAt)
    }

    // 16. Stale button or expired offer
    @Test
    fun test16_staleButtonOrExpiredOffer() = runTest {
        val raw = "DoorDash New Order\nMerchant: Chipotle\n$12.00\n3.0 miles\nAccept"
        val parsed = parser.parse(raw)
        val bridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot() = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Offer expired • Looking for orders",
                controls = emptyList()
            )
            override suspend fun dispatchTap(control: CapturedControlNode) = false
        }
        val machine = AutomationStateMachine(cancellationIntervalMs = 0L, declineVerificationIntervalMs = 0L)
        val res = machine.executeDecision(
            offerId = "o16",
            expectedFingerprint = parsed.fingerprint,
            action = AutomationDecisionAction.AUTO_ACCEPT,
            adapter = doorDashAdapter,
            bridge = bridge,
            extractFingerprint = { if (doorDashAdapter.isOfferScreen(it)) parser.parse(it.screenText).fingerprint else null }
        )
        assertEquals(AutomationState.FAILED_STALE_OR_EXPIRED, res.finalState)
        assertEquals(0, res.dispatchCount)
    }

    // 17. Photo completion (pickup scan != completion, photo alone != completion, corroborated photo == completion)
    @Test
    fun test17_photoCompletionRequiresCorroboration() {
        val offer = buildOfferEntity("o17", "Chipotle", 12.0, 3.0, workflowType = DeliveryWorkflowType.PHOTO_DELIVERY)

        val pickupReceipt = lifecycleEngine.validateAndApplyCompletionEvidence(
            offer, DeliveryWorkflowType.PHOTO_DELIVERY,
            CompletionEvidence(CompletionEvidenceKind.PICKUP_RECEIPT_SCAN, corroboratedByPlatformCompletion = true)
        )
        assertFalse(pickupReceipt.transitioned)

        val photoOnly = lifecycleEngine.validateAndApplyCompletionEvidence(
            offer, DeliveryWorkflowType.PHOTO_DELIVERY,
            CompletionEvidence(CompletionEvidenceKind.DROPOFF_PHOTO_ONLY, corroboratedByPlatformCompletion = false)
        )
        assertFalse(photoOnly.transitioned)

        val corroborated = lifecycleEngine.validateAndApplyCompletionEvidence(
            offer, DeliveryWorkflowType.PHOTO_DELIVERY,
            CompletionEvidence(CompletionEvidenceKind.DROPOFF_PHOTO_CORROBORATED, corroboratedByPlatformCompletion = true)
        )
        assertTrue(corroborated.transitioned)
        assertEquals(OfferStatus.COMPLETED, corroborated.updatedOffer.status)
    }

    // 18. Handed-to-customer completion
    @Test
    fun test18_handedToCustomerCompletion() {
        val offer = buildOfferEntity("o18", "Panera", 10.50, 2.8, workflowType = DeliveryWorkflowType.HANDOFF_DELIVERY)
        val res = lifecycleEngine.validateAndApplyCompletionEvidence(
            offer, DeliveryWorkflowType.HANDOFF_DELIVERY,
            CompletionEvidence(CompletionEvidenceKind.HANDOFF_CONFIRMED, corroboratedByPlatformCompletion = true)
        )
        assertTrue(res.transitioned)
        assertEquals(OfferStatus.COMPLETED, res.updatedOffer.status)
    }

    // 19. Customer PIN completion (never bypassed)
    @Test
    fun test19_customerPinCompletionCannotBeBypassed() {
        val offer = buildOfferEntity("o19", "Sushi House", 14.00, 3.5, workflowType = DeliveryWorkflowType.PIN_DELIVERY)
        val unverified = lifecycleEngine.validateAndApplyCompletionEvidence(
            offer, DeliveryWorkflowType.PIN_DELIVERY,
            CompletionEvidence(CompletionEvidenceKind.CUSTOMER_PIN_VERIFIED, corroboratedByPlatformCompletion = true, pinVerifiedByPlatform = false)
        )
        assertFalse(unverified.transitioned)

        val verified = lifecycleEngine.validateAndApplyCompletionEvidence(
            offer, DeliveryWorkflowType.PIN_DELIVERY,
            CompletionEvidence(CompletionEvidenceKind.CUSTOMER_PIN_VERIFIED, corroboratedByPlatformCompletion = true, pinVerifiedByPlatform = true)
        )
        assertTrue(verified.transitioned)
        assertEquals(OfferStatus.COMPLETED, verified.updatedOffer.status)
    }

    // 20. Signature completion (ID + signature cannot be bypassed)
    @Test
    fun test20_signatureCompletionRequiresIdAndSignature() {
        val offer = buildOfferEntity("o20", "Total Wine", 18.50, 4.2, workflowType = DeliveryWorkflowType.SIGNATURE_DELIVERY)
        val missingId = lifecycleEngine.validateAndApplyCompletionEvidence(
            offer, DeliveryWorkflowType.SIGNATURE_DELIVERY,
            CompletionEvidence(
                CompletionEvidenceKind.CUSTOMER_SIGNATURE_VERIFIED,
                corroboratedByPlatformCompletion = true,
                identityOrEligibilityChecked = false,
                signatureSubmittedByPlatform = true
            )
        )
        assertFalse(missingId.transitioned)

        val complete = lifecycleEngine.validateAndApplyCompletionEvidence(
            offer, DeliveryWorkflowType.SIGNATURE_DELIVERY,
            CompletionEvidence(
                CompletionEvidenceKind.CUSTOMER_SIGNATURE_VERIFIED,
                corroboratedByPlatformCompletion = true,
                identityOrEligibilityChecked = true,
                signatureSubmittedByPlatform = true
            )
        )
        assertTrue(complete.transitioned)
        assertEquals(OfferStatus.COMPLETED, complete.updatedOffer.status)
    }

    // 21. Partial stacked completion + duplicate screenshot protection
    @Test
    fun test21_partialStackedCompletionAndDuplicateScreenshotProtection() {
        val parent = buildOfferEntity("o21", "Stack Co", 19.00, 5.0, 26, 1, 2)
        val stops = stackedManager.createInitialStopsForSession(parent, listOf("Stack Co"), listOf("Customer 1", "Customer 2"))

        val first = stackedManager.markStopDelivered(
            parent, stops, stops[0].id,
            CompletionEvidence(CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED, true, evidenceKey = "same_screen_hash")
        )
        assertEquals("1/2 completed", first.progress.progressText)
        assertFalse(first.updatedParent.status.isCompletedOrReconciled())

        // Repeated screenshot of same customer must NOT increment counter
        val duplicate = stackedManager.markStopDelivered(
            first.updatedParent, first.updatedStops, first.updatedStops[1].id,
            CompletionEvidence(CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED, true, evidenceKey = "same_screen_hash")
        )
        assertTrue(duplicate.duplicateEvidenceIgnored)
        assertEquals("1/2 completed", duplicate.progress.progressText)
    }

    // 22. Canceled individual delivery stop
    @Test
    fun test22_canceledIndividualDeliveryStop() {
        val parent = buildOfferEntity("o22", "Stack Cafe", 17.50, 4.5, 24, 1, 2)
        val stops = stackedManager.createInitialStopsForSession(parent, listOf("Stack Cafe"), listOf("Customer 1", "Customer 2"))

        val canceledFirst = stackedManager.markStopCanceled(parent, stops, stops[0].id)
        assertEquals(StopStatus.CANCELED, canceledFirst.updatedStops[0].status)
        assertEquals(StopStatus.IN_PROGRESS, canceledFirst.updatedStops[1].status)
        assertFalse(canceledFirst.progress.allResolved)

        val deliveredSecond = stackedManager.markStopDelivered(
            canceledFirst.updatedParent, canceledFirst.updatedStops, canceledFirst.updatedStops[1].id,
            CompletionEvidence(CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED, true, evidenceKey = "ev_second")
        )
        assertTrue(deliveredSecond.progress.allResolved)
        assertEquals(OfferStatus.COMPLETED, deliveredSecond.updatedParent.status)
    }

    // 23. Hidden or increased final payout
    @Test
    fun test23_hiddenOrIncreasedFinalPayout() {
        val offer = buildOfferEntity("o23", "Steakhouse", 12.50, 4.0, status = OfferStatus.COMPLETED)
        val reconciled = earningsEngine.reconcileFinalPayout(offer, 19.25)
        assertEquals(12.50, reconciled.offeredPayout, 0.001)
        assertEquals(19.25, reconciled.verifiedFinalPayout!!, 0.001)
        assertEquals(19.25, reconciled.effectivePayout, 0.001)
        assertEquals(OfferStatus.EARNINGS_RECONCILED, reconciled.status)
    }

    // 24. Additional tip reconciliation
    @Test
    fun test24_additionalTipReconciliation() {
        val offer = buildOfferEntity("o24", "Sushi Bar", 14.00, 3.5, status = OfferStatus.COMPLETED).copy(verifiedFinalPayout = 14.00)
        val res = earningsEngine.applyAdditionalTip(offer, 5.00, "tip_key_001")
        assertTrue(res.applied)
        assertEquals(5.00, res.updatedOffer.additionalTip, 0.001)
        assertEquals(19.00, res.updatedOffer.effectivePayout, 0.001)
    }

    // 25. Duplicate tip prevention
    @Test
    fun test25_duplicateTipPrevention() {
        val offer = buildOfferEntity("o25", "Sushi Bar", 14.00, 3.5, status = OfferStatus.COMPLETED).copy(verifiedFinalPayout = 14.00)
        val first = earningsEngine.applyAdditionalTip(offer, 5.00, "tip_key_dup")
        val second = earningsEngine.applyAdditionalTip(first.updatedOffer, 5.00, "tip_key_dup")
        assertTrue(first.applied)
        assertFalse(second.applied)
        assertTrue(second.duplicatePrevented)
        assertEquals(5.00, second.updatedOffer.additionalTip, 0.001)
        assertEquals(19.00, second.updatedOffer.effectivePayout, 0.001)
    }

    // 26. Manual earnings adjustment (preserves original offer, avoids double counting on reconcile)
    @Test
    fun test26_manualEarningsAdjustmentNoOverwriteOrDoubleCount() {
        val now = System.currentTimeMillis()
        val offer = buildOfferEntity("o26", "Chipotle", 12.00, 3.0, status = OfferStatus.COMPLETED, createdAt = now).copy(completedAt = now)
        val adj = earningsEngine.createManualAdjustment(15.00, "Unrecognized offer", "Target", dateEpochMillis = now)

        val beforeReconcile = earningsEngine.calculateReport(listOf(offer), listOf(adj), now - 10_000, now + 10_000)
        assertEquals(27.00, beforeReconcile.grossEarnings, 0.001)
        assertEquals(12.00, offer.offeredPayout, 0.001) // Original offer untouched

        // Later recognized order reconciles against manual entry -> no double count
        val laterOffer = buildOfferEntity("o26b", "Target", 15.00, 4.0, status = OfferStatus.COMPLETED, createdAt = now).copy(completedAt = now)
        val reconciledAdj = earningsEngine.linkManualAdjustmentToRecognizedOffer(adj, laterOffer.id)
        val afterReconcile = earningsEngine.calculateReport(listOf(offer, laterOffer), listOf(reconciledAdj), now - 10_000, now + 10_000)
        assertEquals(27.00, afterReconcile.grossEarnings, 0.001)
    }

    // 27. Stale active delivery reset
    @Test
    fun test27_staleActiveDeliveryReset() = runTest {
        val active = buildOfferEntity("o27", "Chipotle", 11.00, 3.2, status = OfferStatus.TRAVELING_TO_MERCHANT)
        repository.upsertOffer(active)
        assertNotNull(repository.getActiveDeliverySession())

        val reset = lifecycleEngine.resetStaleActiveDelivery(active)
        repository.updateOffer(reset.updatedOffer)

        assertNull(repository.getActiveDeliverySession())
        assertEquals(OfferStatus.NEEDS_REVIEW, repository.getOfferById("o27")!!.status)
    }

    // 28. Safe history clearing (preserves earnings, saved profiles, and settings!)
    @Test
    fun test28_safeHistoryClearingPreservesEarningsAndProfiles() = runTest {
        repository.ensureDefaultProfilesSeeded()
        val now = System.currentTimeMillis()
        val completed = buildOfferEntity("o28", "Panera", 16.00, 4.0, status = OfferStatus.COMPLETED, createdAt = now).copy(completedAt = now)
        repository.upsertOffer(completed)

        repository.clearHistorySafely()

        val visibleHistory = repository.visibleHistoryOffers.first()
        assertTrue("Visible history should be empty after safe clear", visibleHistory.isEmpty())

        // Verified earnings & profiles MUST still be intact!
        val allFinancialOffers = repository.getAllOffersSnapshot()
        val report = earningsEngine.calculateReport(allFinancialOffers, emptyList(), now - 60_000, now + 60_000)
        assertEquals(16.00, report.grossEarnings, 0.001)
        assertTrue(repository.allProfiles.first().isNotEmpty())
    }

    // 29. Data preservation during application upgrades (MIGRATION_1_2)
    @Test
    fun test29_dataPreservationDuringDatabaseMigration1To2() {
        val dbName = "migration_test_v1_v2.db"
        context.deleteDatabase(dbName)

        // Create a real v1 schema SQLite database with pre-existing earnings adjustment & observation
        val helperConfig = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE merchant_observations (
                            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            offerId TEXT NOT NULL,
                            merchantName TEXT NOT NULL,
                            merchantLocationId TEXT NOT NULL,
                            dayOfWeek INTEGER NOT NULL,
                            hourOfDay INTEGER NOT NULL,
                            waitSeconds INTEGER NOT NULL,
                            isShopping INTEGER NOT NULL,
                            shoppingItems INTEGER NOT NULL,
                            estimatedMinutes INTEGER NOT NULL,
                            actualMinutes INTEGER NOT NULL,
                            offeredPayout REAL NOT NULL,
                            finalPayout REAL NOT NULL,
                            listedMileage REAL NOT NULL,
                            actualMileage REAL,
                            observedAt INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE earnings_adjustments (
                            id TEXT PRIMARY KEY NOT NULL,
                            amount REAL NOT NULL,
                            dateEpochMillis INTEGER NOT NULL,
                            merchantName TEXT,
                            reason TEXT NOT NULL,
                            createdAt INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        "INSERT INTO merchant_observations (offerId, merchantName, merchantLocationId, dayOfWeek, hourOfDay, waitSeconds, isShopping, shoppingItems, estimatedMinutes, actualMinutes, offeredPayout, finalPayout, listedMileage, observedAt) VALUES ('o1', 'Chipotle', 'doordash_chipotle', 2, 12, 300, 0, 0, 18, 20, 12.0, 12.0, 3.5, 1700000000000)"
                    )
                    db.execSQL(
                        "INSERT INTO earnings_adjustments (id, amount, dateEpochMillis, merchantName, reason, createdAt) VALUES ('adj_v1', 22.50, 1700000000000, 'Target', 'Peak pay promo', 1700000000000)"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(helperConfig)
        val sqliteDb = helper.writableDatabase
        DashWiseDatabase.MIGRATION_1_2.migrate(sqliteDb)

        sqliteDb.query("SELECT merchantName, zoneId FROM merchant_observations WHERE offerId = 'o1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Chipotle", c.getString(0))
            assertEquals("Primary Zone", c.getString(1))
        }
        sqliteDb.query("SELECT amount, reconciledOfferId FROM earnings_adjustments WHERE id = 'adj_v1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(22.50, c.getDouble(0), 0.001)
            assertTrue(c.isNull(1))
        }
        helper.close()
        context.deleteDatabase(dbName)
    }

    // 30. OCR timeout recovery
    @Test
    fun test30_ocrTimeoutRecovery() = runTest {
        val hangingBackend = object : TextRecognitionBackend {
            override suspend fun recognize(bitmap: Bitmap): String {
                delay(5_000L) // Exceeds timeout
                return "Should not return"
            }
        }
        val engine = MlKitOcrEngine(backend = hangingBackend, defaultTimeoutMs = 50L)
        val dummyBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val result = engine.recognizeBitmap(dummyBitmap, timeoutMs = 50L)
        assertTrue("Expected OcrResult.TimedOut, got $result", result is OcrResult.TimedOut)
        assertTrue((result as OcrResult.TimedOut).recovered)

        // Verify semaphore lock was released cleanly and a subsequent fast call succeeds
        val fastBackend = object : TextRecognitionBackend {
            override suspend fun recognize(bitmap: Bitmap) = "Merchant: Chipotle\n$11.00\n3.0 mi"
        }
        val recoveredEngine = MlKitOcrEngine(backend = fastBackend, defaultTimeoutMs = 500L)
        val second = recoveredEngine.recognizeBitmap(dummyBitmap)
        assertTrue(second is OcrResult.Success)
    }

    // Bonus verification: DAI Observation Mode wait stopwatch & non-double-counted duration delta
    @Test
    fun testBonus_daiObservationWaitStopwatchAndConfidence() {
        val now = System.currentTimeMillis()
        val arrived = buildOfferEntity("dai1", "Wingstop", 11.00, 3.0, minutes = 18, status = OfferStatus.ACCEPTED)
        val atStore = lifecycleEngine.transitionTo(arrived, OfferStatus.ARRIVED_AT_MERCHANT, now).updatedOffer
        val pickedUp = lifecycleEngine.transitionTo(atStore, OfferStatus.PICKUP_COMPLETED, now + 780_000L).updatedOffer
        assertEquals(780, pickedUp.merchantWaitSeconds) // 13 min wait

        val completed = pickedUp.copy(status = OfferStatus.COMPLETED, completedAt = now + 1_800_000L, actualMinutes = 26)
        val obs = (1..5).map { idx ->
            daiEngine.buildObservationFromCompletedOffer(
                completed.copy(id = "dai_$idx", completedAt = now - idx * 3_600_000L)
            )!!
        }
        val insights = daiEngine.analyze(obs, predictiveEnabled = true, now = now)
        assertTrue(insights.adaptiveRatingEligible)
        assertEquals(13.0, insights.merchantRankings.first().averageWaitMinutes, 0.1)
        val (delta, confidence) = daiEngine.computeAdaptiveDurationDeltaMinutes(completed.merchantLocationId, obs, now)
        assertTrue("Expected positive duration bias delta for slow merchant, got $delta", delta > 0.0)
        assertTrue(confidence > 0.3)
    }

    // Verify erasing today's totals resets today without touching earlier days or profiles
    @Test
    fun test31_eraseDayTotalsPreservesEarlierDaysAndProfiles() = runTest {
        repository.ensureDefaultProfilesSeeded()
        val now = System.currentTimeMillis()
        val (todayStart, todayEnd) = earningsEngine.computeDateBounds(com.example.dashwise.model.ReportDateRange.TODAY, now)
        val yesterdayTime = todayStart - 3_600_000L

        val todayOffer = buildOfferEntity("today1", "Chipotle", 15.00, 4.0, status = OfferStatus.COMPLETED, createdAt = now).copy(completedAt = now)
        val yesterdayOffer = buildOfferEntity("yest1", "Panera", 18.00, 5.0, status = OfferStatus.COMPLETED, createdAt = yesterdayTime).copy(completedAt = yesterdayTime)
        repository.upsertOffer(todayOffer)
        repository.upsertOffer(yesterdayOffer)

        val todayAdj = earningsEngine.createManualAdjustment(6.00, "Promo", "Chipotle", dateEpochMillis = now)
        val yestAdj = earningsEngine.createManualAdjustment(4.00, "Promo", "Panera", dateEpochMillis = yesterdayTime)
        repository.addEarningsAdjustment(todayAdj)
        repository.addEarningsAdjustment(yestAdj)

        val erasedCount = repository.eraseDayTotals(todayStart, todayEnd)
        assertEquals(1, erasedCount)

        val remainingOffers = repository.getAllOffersSnapshot()
        val remainingAdjustments = repository.getAllAdjustments()
        val todayReport = earningsEngine.calculateReport(remainingOffers, remainingAdjustments, todayStart, todayEnd, includeSimulated = false)
        assertEquals(0.0, todayReport.grossEarnings, 0.001)
        assertEquals(0, todayReport.completedDeliveries)

        assertEquals(1, remainingOffers.size)
        assertEquals("yest1", remainingOffers.first().id)
        assertEquals(1, remainingAdjustments.size)
        assertEquals(yestAdj.id, remainingAdjustments.first().id)
        assertTrue(repository.allProfiles.first().isNotEmpty())
    }

    // Verify erasing all live order history clears orders/stops/events while preserving profiles
    @Test
    fun test32_eraseLiveOrderHistoryAndPurgeSimulatedOrders() = runTest {
        repository.ensureDefaultProfilesSeeded()
        val now = System.currentTimeMillis()
        val realOffer = buildOfferEntity("live1", "Sweetgreen", 14.00, 3.5, status = OfferStatus.COMPLETED, createdAt = now).copy(completedAt = now, isSimulated = false)
        val legacySim = buildOfferEntity("sim1", "Legacy Sim", 10.00, 2.0, status = OfferStatus.COMPLETED, createdAt = now).copy(completedAt = now, isSimulated = true)
        repository.upsertOffer(realOffer)
        repository.upsertOffer(legacySim)
        repository.recordLifecycleEvent(realOffer.id, realOffer.anonymousOrderId, "COMPLETED", "Done", now)

        // Purging legacy simulated orders keeps real orders
        val purged = repository.purgeSimulatedOrders()
        assertEquals(1, purged)
        assertEquals(1, repository.getAllOffersSnapshot().size)
        assertEquals("live1", repository.getAllOffersSnapshot().first().id)

        // Erasing all live order history wipes orders & events but keeps saved profiles
        repository.eraseLiveOrderHistory(includeAdjustments = true)
        assertTrue(repository.getAllOffersSnapshot().isEmpty())
        assertTrue(repository.getEventsForOffer("live1").isEmpty())
        assertTrue(repository.allProfiles.first().isNotEmpty())
    }

    // 33. Shipt & shopping item count detection, merchant filtering, and Smart Rating item-count adjustment
    @Test
    fun test33_shiptShoppingItemDetectionAndScoreAdjustment() {
        // Multi-format item & unit extraction across Shipt and DoorDash layouts
        val shiptUniqueTotal = parser.parse(
            """
            Google Map
            Target - Chester
            Review your order?
            $13.10 pay plus $0 est tip
            14 unique • 22 total
            4.2 mi
            35 min
            Claim
            """.trimIndent(),
            platformHint = DeliveryPlatform.SHIPT
        )
        assertEquals("Target - Chester", shiptUniqueTotal.merchantName)
        assertEquals(13.10, shiptUniqueTotal.offeredPayout!!, 0.01)
        assertEquals(14, shiptUniqueTotal.shoppingItemCount)
        assertEquals(22, shiptUniqueTotal.shoppingUnitCount)
        assertTrue(shiptUniqueTotal.isShopping)
        assertEquals(1, shiptUniqueTotal.dropoffCount)
        assertFalse("Single-customer offer must not be mislabeled as stacked", shiptUniqueTotal.isStacked)

        val multilineItems = parser.parse(
            """
            Target
            $9.50
            2.1 mi
            Items
            18
            Claim
            """.trimIndent(),
            platformHint = DeliveryPlatform.SHIPT
        )
        assertEquals(18, multilineItems.shoppingItemCount)
        assertTrue(multilineItems.isShopping)

        val countThenNewlineItems = parser.parse(
            """
            Meijer
            $11.20
            3.0 mi
            16
            items
            Claim
            """.trimIndent(),
            platformHint = DeliveryPlatform.SHIPT
        )
        assertEquals(16, countThenNewlineItems.shoppingItemCount)

        // Smart Rating must meaningfully reduce the score when item count is high vs low for identical pay/miles
        val lightShop = ratingEngine.evaluate(
            SmartRatingInput(
                offeredPayout = 12.00,
                listedMileage = 2.5,
                estimatedMinutes = 12,
                isShopping = true,
                shoppingItemCount = 3,
                shoppingUnitCount = 4,
                platformDurationIncludesShopping = false
            )
        )
        val heavyShop = ratingEngine.evaluate(
            SmartRatingInput(
                offeredPayout = 12.00,
                listedMileage = 2.5,
                estimatedMinutes = 12,
                isShopping = true,
                shoppingItemCount = 32,
                shoppingUnitCount = 45,
                platformDurationIncludesShopping = false
            )
        )
        assertTrue(
            "Heavy shopping order (${heavyShop.score}) must score significantly lower than light shopping order (${lightShop.score})",
            heavyShop.score <= lightShop.score - 15
        )
        assertTrue(
            "Heavy shopping order effective minutes (${heavyShop.effectiveMinutes}) should exceed 35m when driving-only time is supplemented with shopping labor",
            heavyShop.effectiveMinutes > 35.0
        )
    }

    // 34. Shipt "Mark as delivered" finishing screen classification & slide-to-complete lifecycle reconciliation
    @Test
    fun test34_shiptMarkAsDeliveredScreenAndSlideCompletion() = runTest {
        val shiptAdapter = ShiptAdapter()
        val now = System.currentTimeMillis()

        // Exact text layout from real Shipt Shopper finishing screen
        val markAsDeliveredScreen = CapturedScreenSnapshot(
            packageName = "com.shipt.shopper",
            screenText = """
                Target - Chester
                Today, 4 pm–5 pm
                Amy M.
                $8.65 pay plus $0 est tip
                Prepaid
                Delivery address
                11913 Middlecoff Dr
                Chester, VA 23836
                Time estimates
                Add note
                Save a note about this member
                Shopping details
                For items not found
                Contact member
                Shopped items
                Mark as delivered
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode(
                    controlId = "shipt_mark_delivered",
                    label = "Mark as delivered",
                    isClickable = true,
                    isEnabled = true
                )
            ),
            capturedAt = now
        )

        assertFalse("Active Shipt finishing screen must NOT be treated as an incoming offer", shiptAdapter.isOfferScreen(markAsDeliveredScreen))
        assertTrue("Shipt Mark as delivered screen must be detected", shiptAdapter.isMarkAsDeliveredScreen(markAsDeliveredScreen))

        val parsedFinish = shiptAdapter.parseOffer(markAsDeliveredScreen, parser)
        assertEquals("Target - Chester", parsedFinish.merchantName)
        assertEquals(8.65, parsedFinish.offeredPayout!!, 0.01)

        // End-to-end LiveAutomationCoordinator flow: arm on Mark as delivered -> slide gesture -> return to My orders hub
        val coordinator = LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = SettingsDataStore(context),
            ocrEngine = MlKitOcrEngine(),
            offerParser = parser,
            platformRegistry = PlatformAdapterRegistry(),
            ratingEngine = ratingEngine,
            ruleEvaluator = RuleEvaluator(),
            automationMachine = AutomationStateMachine(),
            lifecycleEngine = lifecycleEngine,
            stackedManager = stackedManager,
            addonManager = addonManager,
            earningsEngine = earningsEngine,
            performanceMonitor = PerformanceMonitor(repository),
            daiEngine = daiEngine,
            soundManager = OfferSoundAlertManager(),
            floatingOverlay = FloatingOfferOverlayManager(context)
        )

        // 1. Driver views Mark as delivered screen -> session created/armed in DROPOFF_VERIFICATION
        coordinator.processLiveScreenSnapshot(markAsDeliveredScreen)
        val armedSession = repository.getActiveDeliverySession()
        assertNotNull("Active Shipt session should be tracked when Mark as delivered appears", armedSession)
        assertEquals("Target - Chester", armedSession!!.merchantName)
        assertEquals(OfferStatus.DROPOFF_VERIFICATION, armedSession.status)

        // 2. Driver slides "Mark as delivered" across (scroll/slide event + intermediate redraw)
        coordinator.onPlatformInteractionEvent(
            packageName = "com.shipt.shopper",
            eventText = "Mark as delivered",
            isSlideGesture = true,
            eventTimeMs = now + 500L
        )
        coordinator.processLiveScreenSnapshot(markAsDeliveredScreen.copy(capturedAt = now + 700L))

        // 3. Shipt transitions to My orders hub after slide completes
        val postDeliveryHub = CapturedScreenSnapshot(
            packageName = "com.shipt.shopper",
            screenText = """
                My orders
                No claimed orders
                Available orders
                Open Metro
            """.trimIndent(),
            capturedAt = now + 1_100L
        )
        assertTrue(shiptAdapter.isPostDeliveryHubScreen(postDeliveryHub))
        coordinator.processLiveScreenSnapshot(postDeliveryHub)

        // Verify order is now COMPLETED / EARNINGS_RECONCILED with $8.65 reconciled payout and no active delivery remaining
        assertNull("Active delivery should clear after Shipt slide completion", repository.getActiveDeliverySession())
        val finalOrder = repository.getOfferById(armedSession.id)
        assertNotNull(finalOrder)
        assertEquals(OfferStatus.EARNINGS_RECONCILED, finalOrder!!.status)
        assertEquals(8.65, finalOrder.effectivePayout, 0.01)
    }

    // 35. Real DoorDash Dasher (com.doordash.driverapp) & Uber Driver (com.ubercab.driver) recognition + overlay scoring
    @Test
    fun test35_doordashDasherAndUberDriverRecognitionAndOverlayEvaluation() = runTest {
        val registry = PlatformAdapterRegistry()
        val now = System.currentTimeMillis()

        // Verify real DoorDash Dasher package name resolves properly
        val ddAdapter = registry.resolveByPackage("com.doordash.driverapp")
        assertNotNull("Real DoorDash Dasher package com.doordash.driverapp must resolve", ddAdapter)
        assertEquals(DeliveryPlatform.DOORDASH, ddAdapter!!.platform)

        val uberAdapter = registry.resolveByPackage("com.ubercab.driver")
        assertNotNull("Real Uber Driver package com.ubercab.driver must resolve", uberAdapter)
        assertEquals(DeliveryPlatform.UBER_EATS, uberAdapter!!.platform)

        val coordinator = LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = SettingsDataStore(context),
            ocrEngine = MlKitOcrEngine(),
            offerParser = parser,
            platformRegistry = registry,
            ratingEngine = ratingEngine,
            ruleEvaluator = RuleEvaluator(),
            automationMachine = AutomationStateMachine(),
            lifecycleEngine = lifecycleEngine,
            stackedManager = stackedManager,
            addonManager = addonManager,
            earningsEngine = earningsEngine,
            performanceMonitor = PerformanceMonitor(repository),
            daiEngine = daiEngine,
            soundManager = OfferSoundAlertManager(),
            floatingOverlay = FloatingOfferOverlayManager(context)
        )

        // 1. Real DoorDash Dasher offer screen
        val dasherOffer = CapturedScreenSnapshot(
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
                CapturedControlNode("decline_btn", "Decline", isClickable = true, isEnabled = true),
                CapturedControlNode("accept_btn", "Accept", isClickable = true, isEnabled = true)
            ),
            capturedAt = now
        )
        assertTrue(ddAdapter.isOfferScreen(dasherOffer))
        coordinator.processLiveScreenSnapshot(dasherOffer)
        val ddOverlay = coordinator.liveOverlay.value
        assertNotNull("DoorDash Dasher offer must produce a scored live overlay", ddOverlay)
        assertEquals(DeliveryPlatform.DOORDASH, ddOverlay!!.offer.platform)
        assertEquals("Chipotle Mexican Grill", ddOverlay.offer.merchantName)
        assertEquals(12.50, ddOverlay.offer.offeredPayout, 0.01)
        assertEquals(3.4, ddOverlay.offer.listedMileage, 0.01)
        assertTrue("Smart Rating score must be > 0", ddOverlay.rating.score > 0)

        // 2. Real Uber Driver Exclusive offer screen
        val uberExclusive = CapturedScreenSnapshot(
            packageName = "com.ubercab.driver",
            screenText = """
                Exclusive
                Delivery
                $11.50
                Includes expected tip
                21 mins (4.3 mi) total
                McDonald's
                Accept
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("uber_accept", "Accept", isClickable = true, isEnabled = true)
            ),
            capturedAt = now + 2_000L
        )
        assertTrue(uberAdapter.isOfferScreen(uberExclusive))
        coordinator.processLiveScreenSnapshot(uberExclusive)
        val uberOverlay = coordinator.liveOverlay.value
        assertNotNull("Uber Driver Exclusive offer must produce a scored live overlay", uberOverlay)
        assertEquals(DeliveryPlatform.UBER_EATS, uberOverlay!!.offer.platform)
        assertEquals("McDonald's", uberOverlay.offer.merchantName)
        assertEquals(11.50, uberOverlay.offer.offeredPayout, 0.01)
        assertEquals(4.3, uberOverlay.offer.listedMileage, 0.01)
        assertEquals(21, uberOverlay.offer.estimatedMinutes)
        assertTrue(uberOverlay.rating.score > 0)

        // 3. Uber Driver Trip Radar / Match with 2-part away+trip distance and Delivery (2) stack
        val uberTripRadar = CapturedScreenSnapshot(
            packageName = "com.ubercab.driver",
            screenText = """
                Trip Radar
                Delivery (2)
                $14.20
                Includes expected tip
                4 mins (0.8 mi) away
                22 mins (5.1 mi) trip
                Taco Bell
                Match
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("uber_match", "Match", isClickable = true, isEnabled = true)
            ),
            capturedAt = now + 4_000L
        )
        assertTrue(uberAdapter.isOfferScreen(uberTripRadar))
        val parsedTripRadar = uberAdapter.parseOffer(uberTripRadar, parser)
        assertEquals("Taco Bell", parsedTripRadar.merchantName)
        assertEquals(14.20, parsedTripRadar.offeredPayout!!, 0.01)
        assertEquals(5.9, parsedTripRadar.listedMileage!!, 0.05)
        assertEquals(26, parsedTripRadar.estimatedMinutes)
        assertEquals(2, parsedTripRadar.dropoffCount)
        assertTrue(parsedTripRadar.isStacked)

        // 4. Non-offer Uber Driver online/idle screen must NOT trigger offer recognition
        val uberIdle = CapturedScreenSnapshot(
            packageName = "com.ubercab.driver",
            screenText = """
                You're online
                Finding trips
                $42.50 today
            """.trimIndent(),
            capturedAt = now + 6_000L
        )
        assertFalse("Uber Driver idle/finding trips screen must not trigger offer recognition", uberAdapter.isOfferScreen(uberIdle))
    }

    // 36. Duplicate offer protection prevents catching the same Shipt/platform offer multiple times
    @Test
    fun test36_duplicateOfferCaptureProtectionAcrossShiptAndOverlayClose() = runTest {
        val now = System.currentTimeMillis()
        val coordinator = LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = SettingsDataStore(context),
            ocrEngine = MlKitOcrEngine(),
            offerParser = parser,
            platformRegistry = PlatformAdapterRegistry(),
            ratingEngine = ratingEngine,
            ruleEvaluator = RuleEvaluator(),
            automationMachine = AutomationStateMachine(),
            lifecycleEngine = lifecycleEngine,
            stackedManager = stackedManager,
            addonManager = addonManager,
            earningsEngine = earningsEngine,
            performanceMonitor = PerformanceMonitor(repository),
            daiEngine = daiEngine,
            soundManager = OfferSoundAlertManager(),
            floatingOverlay = FloatingOfferOverlayManager(context)
        )

        val shiptPass1 = CapturedScreenSnapshot(
            packageName = "com.shipt.shopper",
            screenText = """
                Open Metro
                Target - Chester
                $13.10 est. pay
                8.8 mi
                42 min
                Claim
            """.trimIndent(),
            controls = listOf(CapturedControlNode("claim_btn", "Claim", isClickable = true, isEnabled = true)),
            capturedAt = now
        )

        // First capture
        coordinator.processLiveScreenSnapshot(shiptPass1)
        assertEquals(1, repository.getAllOffersSnapshot().size)
        val firstOffer = repository.getAllOffersSnapshot().first()
        assertEquals(0, firstOffer.shoppingItemCount)

        // Overlay closes (e.g. user scrolled away and returned 3 minutes later) -> MUST NOT create a duplicate!
        coordinator.hideAllOverlays()
        coordinator.processLiveScreenSnapshot(shiptPass1.copy(capturedAt = now + 180_000L))
        assertEquals("Re-seeing the same Shipt order after overlay closed must not duplicate it", 1, repository.getAllOffersSnapshot().size)

        // Re-scan with slightly different merchant text ("Target") & newly visible item count (14 unique • 22 total)
        // -> MUST upgrade existing offer in place instead of inserting a second record!
        val shiptPass2WithItems = CapturedScreenSnapshot(
            packageName = "com.shipt.shopper",
            screenText = """
                Open Metro
                Target
                $13.10 est. pay
                8.8 mi
                14 unique • 22 total
                Claim
            """.trimIndent(),
            controls = listOf(CapturedControlNode("claim_btn", "Claim", isClickable = true, isEnabled = true)),
            capturedAt = now + 240_000L
        )
        coordinator.processLiveScreenSnapshot(shiptPass2WithItems)
        val allAfterUpgrade = repository.getAllOffersSnapshot()
        assertEquals("Fuzzy match on same payout+miles must enrich existing offer instead of duplicating", 1, allAfterUpgrade.size)
        assertEquals(firstOffer.id, allAfterUpgrade.first().id)
        assertEquals(14, allAfterUpgrade.first().shoppingItemCount)
        assertEquals(22, allAfterUpgrade.first().shoppingUnitCount)

        // Once declined, re-seeing the same offer must NOT duplicate it OR re-open the overlay
        repository.updateOffer(allAfterUpgrade.first().copy(status = OfferStatus.DECLINED))
        coordinator.hideAllOverlays()
        coordinator.processLiveScreenSnapshot(shiptPass2WithItems.copy(capturedAt = now + 300_000L))
        assertEquals(1, repository.getAllOffersSnapshot().size)
        assertNull("Declined offer must not re-open the floating overlay", coordinator.liveOverlay.value)
    }
}
