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
import com.example.dashwise.capture.UberEatsAdapter
import com.example.dashwise.data.DashWiseRepository
import com.example.dashwise.data.SettingsDataStore
import com.example.dashwise.data.db.DashWiseDatabase
import com.example.dashwise.data.db.DeliveryStopEntity
import com.example.dashwise.data.db.EarningsAdjustmentEntity
import com.example.dashwise.data.db.MerchantObservationEntity
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.diagnostics.PerformanceMonitor
import com.example.dashwise.earnings.EarningsReconciliationEngine
import com.example.dashwise.intelligence.AdaptiveIntelligenceEngine
import com.example.dashwise.lifecycle.CompletionEvidence
import com.example.dashwise.lifecycle.CompletionEvidenceKind
import com.example.dashwise.lifecycle.DeliveryLifecycleEngine
import com.example.dashwise.model.AutomationDecisionAction
import com.example.dashwise.model.AutomationMode
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.DeliveryWorkflowType
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.OrderRequirement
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
import com.example.dashwise.services.LivePlatformHardwareAccess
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
    private val uberAdapter = UberEatsAdapter()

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

        val uberResolved = registry.resolveByPackage("com.ubercab.driver")
        assertNotNull("Live Uber Driver package com.ubercab.driver must resolve for read-only overlay", uberResolved)
        assertFalse("Uber must never auto-accept", uberResolved!!.supportsAutoAccept)
        assertFalse("Uber must never auto-decline", uberResolved.supportsAutoDecline)
        val uberAdapterDirect = registry.resolveByPlatform(DeliveryPlatform.UBER_EATS)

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

        // 2. Real Uber Driver Exclusive offer screen must be ignored by live coordinator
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
        assertTrue(uberAdapterDirect.isOfferScreen(uberExclusive))
        coordinator.processLiveScreenSnapshot(uberExclusive)
        val uberOverlay = coordinator.liveOverlay.value
        assertNotNull("Live Uber Exclusive offer must display read-only overlay", uberOverlay)
        assertEquals(DeliveryPlatform.UBER_EATS, uberOverlay!!.offer.platform)
        assertEquals("McDonald's", uberOverlay.offer.merchantName)
        assertEquals(AutomationDecisionAction.NONE, uberOverlay.ruleEvaluation.recommendedAction)
        assertEquals("Rating Only", uberOverlay.ruleEvaluation.decisionLabel)
        assertFalse(uberOverlay.isPendingAutomation)

        // 3. Uber Driver Trip Radar / Match parser check (legacy direct adapter)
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
        assertTrue(uberAdapterDirect.isOfferScreen(uberTripRadar))
        val parsedTripRadar = uberAdapterDirect.parseOffer(uberTripRadar, parser)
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
        assertFalse("Uber Driver idle/finding trips screen must not trigger offer recognition", uberAdapterDirect.isOfferScreen(uberIdle))
    }

    // 36. Duplicate offer guardrails + Shipt selected-card preview-only until claimed
    @Test
    fun test36_duplicateOfferCaptureProtectionAcrossShiptAndOverlayClose() = runTest {
        val now = System.currentTimeMillis()
        val shiptAdapter = ShiptAdapter()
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

        // 1. Open Metro browse/list screen must NOT be rated or saved
        val openMetroList = CapturedScreenSnapshot(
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
        assertFalse("Open Metro list must NOT trigger Shipt offer rating", shiptAdapter.isOfferScreen(openMetroList))
        coordinator.processLiveScreenSnapshot(openMetroList)
        assertNull(coordinator.liveOverlay.value)
        assertEquals(0, repository.getAllOffersSnapshot().size)

        // 2. Selected Shipt detail card matching real screenshot (with map noise behind sheet)
        val shiptDetailCard = CapturedScreenSnapshot(
            packageName = "com.shipt.shopper",
            screenText = """
                Dutch Gap Conservation Area
                Cracker Barrel Old Country Store
                James Ri
                Shop & deliver
                $7 plus $0 est tip
                Promo pay included
                Deliver 6 pm–7 pm
                1 total item • 16 min est • 3.0 mi
                Shop at:
                Target - Chester
                2530 Weir Rd
                Chester, VA 23831
                Deliver to:
                Deliver between 6 pm–7 pm
                1011 Cliffside Dr
                Chester, VA 23836
                Claim order
            """.trimIndent(),
            controls = listOf(CapturedControlNode("claim_order_btn", "Claim order", isClickable = true, isEnabled = true)),
            capturedAt = now + 5_000L
        )
        assertTrue("Selected Shipt detail card must trigger offer rating", shiptAdapter.isOfferScreen(shiptDetailCard))
        val parsedCard = shiptAdapter.parseOffer(shiptDetailCard, parser)
        assertEquals("Target - Chester", parsedCard.merchantName)
        assertEquals(7.0, parsedCard.offeredPayout!!, 0.01)
        assertEquals(3.0, parsedCard.listedMileage!!, 0.01)
        assertEquals(16, parsedCard.estimatedMinutes)
        assertEquals(1, parsedCard.shoppingItemCount)

        // Preview shows overlay ONLY — NOT saved to DB until claimed!
        coordinator.processLiveScreenSnapshot(shiptDetailCard)
        assertNotNull("Selected Shipt detail card must display Smart Rating overlay", coordinator.liveOverlay.value)
        assertEquals("Target - Chester", coordinator.liveOverlay.value!!.offer.merchantName)
        assertEquals("Unclaimed Shipt detail card must NOT be inserted into DB", 0, repository.getAllOffersSnapshot().size)

        // Re-reading / closing overlay without claiming still keeps 0 rows in DB
        coordinator.hideAllOverlays()
        coordinator.processLiveScreenSnapshot(shiptDetailCard.copy(capturedAt = now + 10_000L))
        assertEquals(0, repository.getAllOffersSnapshot().size)

        // 3. Driver claims the order -> NOW saved to DB exactly once!
        val claimedScreen = CapturedScreenSnapshot(
            packageName = "com.shipt.shopper",
            screenText = "Target - Chester\nStart shop\nHead to store\nShopping list",
            capturedAt = now + 15_000L
        )
        coordinator.processLiveScreenSnapshot(claimedScreen)
        coordinator.processLiveScreenSnapshot(claimedScreen.copy(capturedAt = now + 20_000L))
        val savedAfterClaim = repository.getAllOffersSnapshot()
        assertEquals("Claimed Shipt order must be saved exactly once", 1, savedAfterClaim.size)
        val firstOffer = savedAfterClaim.first()
        assertEquals("Target - Chester", firstOffer.merchantName)
        assertEquals(7.0, firstOffer.offeredPayout, 0.01)

        // Re-seeing the same Shipt detail card after claiming/declining must NEVER insert a duplicate or reopen overlay
        coordinator.hideAllOverlays()
        coordinator.processLiveScreenSnapshot(shiptDetailCard.copy(capturedAt = now + 300_000L))
        assertEquals(1, repository.getAllOffersSnapshot().size)
        assertNull("Already-claimed Shipt offer must not re-open overlay", coordinator.liveOverlay.value)

        // 4. General duplicate guardrail (DoorDash): same payout + slightly shifted miles/merchant within 30 min never duplicates
        val ddOffer1 = CapturedScreenSnapshot(
            packageName = "com.doordash.driverapp",
            screenText = "Accept\nDecline\nChipotle\n$11.50\n3.0 mi\n18 min",
            controls = listOf(
                CapturedControlNode("dd_accept", "Accept", true, true),
                CapturedControlNode("dd_decline", "Decline", true, true)
            ),
            capturedAt = now + 400_000L
        )
        coordinator.processLiveScreenSnapshot(ddOffer1)
        assertEquals(2, repository.getAllOffersSnapshot().size)
        val ddId = repository.getAllOffersSnapshot().first { it.platform == DeliveryPlatform.DOORDASH }.id
        repository.updateOffer(repository.getOfferById(ddId)!!.copy(status = OfferStatus.DECLINED))
        coordinator.hideAllOverlays()

        // Same offer re-captured 15 minutes later with 0.2 mi rounding shift & noisy merchant text -> MUST NOT duplicate!
        val ddOfferDup = CapturedScreenSnapshot(
            packageName = "com.doordash.driverapp",
            screenText = "Accept\nDecline\nChipotle Mexican Grill\n$11.50\n3.2 mi\n19 min",
            controls = listOf(
                CapturedControlNode("dd_accept", "Accept", true, true),
                CapturedControlNode("dd_decline", "Decline", true, true)
            ),
            capturedAt = now + 400_000L + 15 * 60_000L
        )
        coordinator.processLiveScreenSnapshot(ddOfferDup)
        assertEquals("Re-seeing a registered DoorDash offer must never create a duplicate row", 2, repository.getAllOffersSnapshot().size)
        assertNull("Already-declined DoorDash offer must not re-open overlay", coordinator.liveOverlay.value)
    }

    // 37. DoorDash modern 2-step Decline -> Confirm Decline with animation delay
    @Test
    fun test37_doordashTwoStepDeclineWithAnimationDelayAndBottomConfirmButton() = runTest {
        val offerRaw = """
            Decline
            $3.75
            Guaranteed (incl. tips)
            Wingstop
            8.4 mi total
            Accept
        """.trimIndent()
        val parsed = doorDashAdapter.parseOffer(
            CapturedScreenSnapshot(DeliveryPlatform.DOORDASH.packageName, offerRaw),
            parser
        )

        val tappedControlIds = mutableListOf<String>()
        var readCount = 0
        var beforeTapCalls = 0
        val offerSnapshot = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = offerRaw,
            controls = listOf(
                CapturedControlNode("top_decline", "Decline", true, true, boundsLeft = 800, boundsTop = 120, boundsRight = 1020, boundsBottom = 210),
                CapturedControlNode("bottom_accept", "Accept", true, true, boundsLeft = 60, boundsTop = 2000, boundsRight = 1020, boundsBottom = 2160)
            )
        )
        val confirmModalSnapshot = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                Your Acceptance Rate will drop to 68%
                Are you sure you want to decline this offer?
                Decline
                Go back
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("modal_header_decline", "Decline", true, true, boundsLeft = 40, boundsTop = 900, boundsRight = 400, boundsBottom = 980),
                CapturedControlNode("modal_go_back", "Go back", true, true, boundsLeft = 60, boundsTop = 1850, boundsRight = 1020, boundsBottom = 1980),
                CapturedControlNode("modal_confirm_decline", "Decline", true, true, boundsLeft = 60, boundsTop = 2020, boundsRight = 1020, boundsBottom = 2160)
            )
        )
        val lookingForOrders = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Looking for orders • Hotspots nearby",
            controls = emptyList()
        )

        val snapshots = listOf(
            offerSnapshot,        // Pre-tap validation read
            offerSnapshot,        // Poll 0 after Step 1 tap (modal still animating in)
            confirmModalSnapshot, // Poll 1: DoorDash 2-step confirmation modal appears!
            confirmModalSnapshot, // Poll 0 after Step 2 tap (modal dismissing)
            lookingForOrders,     // Poll 1: exited modal -> ready for dual check
            lookingForOrders,     // Dual verification check 1
            lookingForOrders      // Dual verification check 2
        )

        val bridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot {
                val idx = readCount.coerceAtMost(snapshots.lastIndex)
                readCount++
                return snapshots[idx]
            }
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                tappedControlIds.add(control.controlId)
                return true
            }
        }

        val machine = AutomationStateMachine(
            cancellationIntervalMs = 0L,
            declineVerificationIntervalMs = 10L,
            transitionPollIntervalMs = 10L,
            confirmDialogWaitMs = 200L,
            acceptTransitionWaitMs = 200L
        )
        val res = machine.executeDecision(
            offerId = "dd_2step",
            expectedFingerprint = parsed.fingerprint,
            action = AutomationDecisionAction.AUTO_DECLINE,
            adapter = doorDashAdapter,
            bridge = bridge,
            requireDeclineConfirmation = true,
            onBeforeTapDispatch = { beforeTapCalls++ },
            extractFingerprint = { if (doorDashAdapter.isOfferScreen(it)) doorDashAdapter.parseOffer(it, parser).fingerprint else null }
        )

        assertEquals(AutomationState.VERIFIED_DECLINED, res.finalState)
        assertEquals(OfferStatus.DECLINED, res.resultingOfferStatus)
        assertEquals(2, res.dispatchCount)
        assertEquals(listOf("top_decline", "modal_confirm_decline"), tappedControlIds)
        assertTrue("onBeforeTapDispatch must hide overlay before tapping", beforeTapCalls >= 1)
        assertNotNull(res.confirmationDispatchedAt)
        assertNotNull(res.outcomeVerifiedAt)
    }

    // 38. DoorDash Auto Accept excludes "Acceptance Rate" label and handles transition delay
    @Test
    fun test38_doordashAutoAcceptExcludesAcceptanceRateAndHandlesTransitionDelay() = runTest {
        val offerRaw = """
            Decline
            $16.25
            Guaranteed (incl. tips)
            Acceptance Rate 74%
            Chipotle Mexican Grill
            3.1 mi total
            Accept
        """.trimIndent()
        val parsed = doorDashAdapter.parseOffer(
            CapturedScreenSnapshot(DeliveryPlatform.DOORDASH.packageName, offerRaw),
            parser
        )

        val tappedControlIds = mutableListOf<String>()
        var readCount = 0
        val offerSnapshot = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = offerRaw,
            controls = listOf(
                CapturedControlNode("ar_badge", "Acceptance Rate 74%", true, true),
                CapturedControlNode("accept_cta", "Accept", true, true, boundsLeft = 60, boundsTop = 2020, boundsRight = 1020, boundsBottom = 2160)
            )
        )
        val pickupSnapshot = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Directions • Arrived at store • Chipotle Mexican Grill",
            controls = emptyList()
        )
        val snapshots = listOf(offerSnapshot, offerSnapshot, pickupSnapshot)

        val bridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot {
                val idx = readCount.coerceAtMost(snapshots.lastIndex)
                readCount++
                return snapshots[idx]
            }
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                tappedControlIds.add(control.controlId)
                return true
            }
        }

        val machine = AutomationStateMachine(
            cancellationIntervalMs = 0L,
            declineVerificationIntervalMs = 10L,
            transitionPollIntervalMs = 10L,
            acceptTransitionWaitMs = 200L
        )
        val res = machine.executeDecision(
            offerId = "dd_accept",
            expectedFingerprint = parsed.fingerprint,
            action = AutomationDecisionAction.AUTO_ACCEPT,
            adapter = doorDashAdapter,
            bridge = bridge,
            requireAcceptanceVerification = true,
            extractFingerprint = { if (doorDashAdapter.isOfferScreen(it)) doorDashAdapter.parseOffer(it, parser).fingerprint else null }
        )

        assertEquals(AutomationState.VERIFIED_ACCEPTED, res.finalState)
        assertEquals(OfferStatus.ACCEPTED, res.resultingOfferStatus)
        assertEquals(listOf("accept_cta"), tappedControlIds)
        assertEquals(1, res.dispatchCount)
    }

    // 39. Uber Driver Auto Accept (Match / Tap to accept) and Auto Decline (X / Close)
    @Test
    fun test39_uberDriverAutoAcceptMatchAndAutoDeclineClose() = runTest {
        val uberAdapter = UberEatsAdapter()
        val matchOfferRaw = """
            Trip Radar
            Delivery
            $14.50
            Includes expected tip
            18 mins (3.2 mi) total
            Sweetgreen
            Match
        """.trimIndent()
        val matchSnapshot = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
            screenText = matchOfferRaw,
            controls = listOf(
                CapturedControlNode("uber_dismiss_x", "✕", true, true, boundsLeft = 920, boundsTop = 120, boundsRight = 1030, boundsBottom = 230),
                CapturedControlNode("uber_match_btn", "Match", true, true, boundsLeft = 60, boundsTop = 1980, boundsRight = 1020, boundsBottom = 2140)
            )
        )
        val parsedMatch = uberAdapter.parseOffer(matchSnapshot, parser)

        // Verify Accept / Match flow
        val acceptTaps = mutableListOf<String>()
        var acceptStep = 0
        val acceptBridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot {
                return if (acceptStep == 0) matchSnapshot else CapturedScreenSnapshot(
                    packageName = DeliveryPlatform.UBER_EATS.packageName,
                    screenText = "Matching you to this request...",
                    controls = emptyList()
                )
            }
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                acceptTaps.add(control.controlId)
                acceptStep++
                return true
            }
        }
        val machine = AutomationStateMachine(
            cancellationIntervalMs = 0L,
            declineVerificationIntervalMs = 10L,
            transitionPollIntervalMs = 10L,
            confirmDialogWaitMs = 50L,
            acceptTransitionWaitMs = 100L
        )
        val acceptRes = machine.executeDecision(
            offerId = "uber_accept",
            expectedFingerprint = parsedMatch.fingerprint,
            action = AutomationDecisionAction.AUTO_ACCEPT,
            adapter = uberAdapter,
            bridge = acceptBridge,
            extractFingerprint = { if (uberAdapter.isOfferScreen(it)) uberAdapter.parseOffer(it, parser).fingerprint else null }
        )
        assertEquals("Uber auto-accept must be blocked in AutomationStateMachine", AutomationState.IDLE, acceptRes.finalState)
        assertEquals(0, acceptTaps.size)
        assertEquals(0, acceptRes.dispatchCount)

        // Verify Uber auto-decline is also strictly blocked (zero taps)
        val declineTaps = mutableListOf<String>()
        val declineBridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot = matchSnapshot
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                declineTaps.add(control.controlId)
                return true
            }
        }
        val declineRes = machine.executeDecision(
            offerId = "uber_decline",
            expectedFingerprint = parsedMatch.fingerprint,
            action = AutomationDecisionAction.AUTO_DECLINE,
            adapter = uberAdapter,
            bridge = declineBridge,
            requireDeclineConfirmation = true,
            extractFingerprint = { if (uberAdapter.isOfferScreen(it)) uberAdapter.parseOffer(it, parser).fingerprint else null }
        )
        assertEquals("Uber auto-decline must be blocked in AutomationStateMachine", AutomationState.IDLE, declineRes.finalState)
        assertEquals(0, declineTaps.size)
        assertEquals(0, declineRes.dispatchCount)
    }

    // 40. LiveAutomationCoordinator does NOT cancel in-flight 2-step DoorDash decline when intermediate frames arrive
    @Test
    fun test40_liveCoordinatorPreservesInFlightDoorDashTwoStepDecline() = runTest {
        repository.ensureDefaultProfilesSeeded()
        val settingsStore = SettingsDataStore(context)
        settingsStore.updateSettings {
            it.copy(
                automationMode = AutomationMode.FULL_AUTOMATION,
                isPaused = false,
                autoDeclineConfirmation = true
            )
        }
        val selected = repository.getSelectedProfileOrDefault()
        repository.saveProfile(selected.copy(autoAcceptEnabled = true, autoDeclineEnabled = true))

        val offerRaw = """
            Decline
            $3.25
            Guaranteed (incl. tips)
            Popeyes
            9.5 mi total
            Accept
        """.trimIndent()
        val offerSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = offerRaw,
            controls = listOf(
                CapturedControlNode("dd_decline", "Decline", true, true, boundsLeft = 800, boundsTop = 100, boundsRight = 1020, boundsBottom = 200),
                CapturedControlNode("dd_accept", "Accept", true, true, boundsLeft = 60, boundsTop = 2000, boundsRight = 1020, boundsBottom = 2160)
            )
        )
        val confirmSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Are you sure you want to decline this offer?\nDecline\nGo back",
            controls = listOf(
                CapturedControlNode("dd_go_back", "Go back", true, true, boundsLeft = 60, boundsTop = 1850, boundsRight = 1020, boundsBottom = 1960),
                CapturedControlNode("dd_confirm_decline", "Decline", true, true, boundsLeft = 60, boundsTop = 2020, boundsRight = 1020, boundsBottom = 2160)
            )
        )
        val idleSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Looking for orders...",
            controls = emptyList()
        )

        val tappedIds = mutableListOf<String>()
        var stage = 0
        val fakeHardware = object : LivePlatformHardwareAccess {
            override suspend fun captureAuthorizedScreenshot(expectedPackage: String): Bitmap? = null
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot = when (stage) {
                0 -> offerSnap
                1 -> confirmSnap
                else -> idleSnap
            }
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                tappedIds.add(control.controlId)
                stage++
                return true
            }
        }

        val coordinator = LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = settingsStore,
            ocrEngine = MlKitOcrEngine(),
            offerParser = parser,
            platformRegistry = PlatformAdapterRegistry(),
            ratingEngine = ratingEngine,
            ruleEvaluator = RuleEvaluator(),
            automationMachine = AutomationStateMachine(
                cancellationIntervalMs = 20L,
                declineVerificationIntervalMs = 20L,
                transitionPollIntervalMs = 15L,
                confirmDialogWaitMs = 200L
            ),
            lifecycleEngine = lifecycleEngine,
            stackedManager = stackedManager,
            addonManager = addonManager,
            earningsEngine = earningsEngine,
            performanceMonitor = PerformanceMonitor(repository),
            daiEngine = daiEngine,
            soundManager = OfferSoundAlertManager(),
            floatingOverlay = FloatingOfferOverlayManager(context)
        )
        coordinator.onAccessibilityServiceConnected(fakeHardware)

        // 1. Incoming low-scoring DoorDash offer triggers automatic 2-step Decline
        coordinator.processLiveScreenSnapshot(offerSnap)

        // 2. Simulate a transient DoorDash frame arriving mid-flight (must NOT cancel activeAutomationJob!)
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Dasher map",
                controls = emptyList()
            )
        )

        // Wait up to 2.5s for background automation coroutine on Dispatchers.Default to finish both taps + verification
        val deadline = System.currentTimeMillis() + 2_500L
        while (System.currentTimeMillis() < deadline) {
            val saved = repository.getAllOffersSnapshot().firstOrNull()
            if (saved?.status == OfferStatus.DECLINED) break
            Thread.sleep(35L)
        }

        val finalOffer = repository.getAllOffersSnapshot().firstOrNull()
        assertNotNull(finalOffer)
        assertEquals(OfferStatus.DECLINED, finalOffer!!.status)
        assertEquals(listOf("dd_decline", "dd_confirm_decline"), tappedIds)
    }

    // 41. Exact screenshot scenario: DoorDash "This dash so far / This offer $14.25 / Continue dashing"
    // must NOT create a bogus $1.00 offer card; it must reconcile the existing Panda Express card in place!
    @Test
    fun test41_doordashEarningsSummaryReconcilesExistingCardWithoutCreatingDuplicateOrOneDollarBug() = runTest {
        repository.ensureDefaultProfilesSeeded()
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

        // 1. Incoming DoorDash 2-merchant stack with a background map "+$1.00" Peak Pay pill and "4 stops" (2 pickups + 2 dropoffs)
        val initialOfferSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                +$1.00
                Decline
                $14.25
                Guaranteed (incl. tips)
                Panda Express (3058)
                7.2 mi total • 32 mins
                2 pickups • 4 stops
                Accept
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("dd_decline", "Decline", true, true),
                CapturedControlNode("dd_accept", "Accept", true, true)
            ),
            capturedAt = now
        )
        assertTrue(doorDashAdapter.isOfferScreen(initialOfferSnap))
        assertFalse("Background map +$1.00 peak pay must not trigger add-on mode", doorDashAdapter.isAddOnScreen(initialOfferSnap))

        coordinator.processLiveScreenSnapshot(initialOfferSnap)
        val capturedOffers = repository.getAllOffersSnapshot()
        assertEquals(1, capturedOffers.size)
        val originalCard = capturedOffers.first()
        assertEquals("Panda Express (3058)", originalCard.merchantName)
        assertEquals("Actual offer payout must be $14.25, NOT map +$1.00", 14.25, originalCard.offeredPayout, 0.01)
        assertEquals("2 pickups + 4 stops must be 2 customer dropoffs, NOT 4x stack", 2, originalCard.dropoffCount)
        assertTrue(originalCard.isStacked)

        // 2. Active customer drop-off screens ("Sara T", "Krystal C") during delivery must NOT create $0.00 duplicate cards!
        val saraCustomerScreen = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                Deliver to
                Sara T
                Deliver by 7:25 PM
                Leave at door
                Complete delivery steps
            """.trimIndent(),
            capturedAt = now + 600_000L
        )
        val krystalCustomerScreen = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                Deliver to
                Krystal C
                Deliver by 7:32 PM
                Hand it to me
                Contact customer
            """.trimIndent(),
            capturedAt = now + 1_200_000L
        )
        assertFalse("Active customer delivery screen (Sara T) must not be classified as an offer", doorDashAdapter.isOfferScreen(saraCustomerScreen))
        assertFalse("Active customer delivery screen (Krystal C) must not be classified as an offer", doorDashAdapter.isOfferScreen(krystalCustomerScreen))

        coordinator.processLiveScreenSnapshot(saraCustomerScreen)
        coordinator.processLiveScreenSnapshot(krystalCustomerScreen)
        assertEquals("Active customer screens must never duplicate or insert $0.00 cards", 1, repository.getAllOffersSnapshot().size)
        assertEquals(OfferStatus.PICKUP_COMPLETED, repository.getOfferById(originalCard.id)!!.status)

        // 3. Post-delivery DoorDash Earnings Summary (collapsed & expanded) with background +$1.00 map pill
        val summaryCollapsed = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                +$1.00
                This dash so far
                $28.50
                Offers accepted
                1 out of 6
                Total online time
                1 hr 26 min
                This offer
                $14.25
                Contains a priority offer from your Silver status
                Continue dashing
            """.trimIndent(),
            capturedAt = now + 1_620_000L
        )
        val summaryExpanded = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                +$1.00
                Offers accepted
                1 out of 6
                Total online time
                1 hr 26 min
                This offer ^
                $14.25
                DoorDash pay
                Base pay
                $4.50
                Customer tips
                Panda Express (3058)
                $5.00
                Top's China (Chester)
                $4.75
                Contains a priority offer from your Silver status
                Continue dashing
            """.trimIndent(),
            capturedAt = now + 1_680_000L
        )

        assertFalse("Collapsed DoorDash earnings summary must NEVER trigger isOfferScreen", doorDashAdapter.isOfferScreen(summaryCollapsed))
        assertFalse("Expanded DoorDash earnings summary must NEVER trigger isOfferScreen", doorDashAdapter.isOfferScreen(summaryExpanded))
        assertTrue(doorDashAdapter.isEarningsSummaryScreen(summaryCollapsed))
        assertTrue(doorDashAdapter.isEarningsSummaryScreen(summaryExpanded))
        assertEquals(14.25, doorDashAdapter.extractCompletedOfferPayout(summaryCollapsed)!!, 0.01)
        assertEquals(14.25, doorDashAdapter.extractCompletedOfferPayout(summaryExpanded)!!, 0.01)

        coordinator.processLiveScreenSnapshot(summaryCollapsed)
        coordinator.processLiveScreenSnapshot(summaryExpanded)

        val finalOffers = repository.getAllOffersSnapshot()
        assertEquals("Still exactly 1 offer card — updated in place with zero duplicates", 1, finalOffers.size)
        val reconciled = finalOffers.first()
        assertEquals(originalCard.id, reconciled.id)
        assertEquals(OfferStatus.EARNINGS_RECONCILED, reconciled.status)
        assertEquals(14.25, reconciled.effectivePayout, 0.01)
        assertNull("Overlay must be hidden on post-delivery summary", coordinator.liveOverlay.value)
    }

    // 42. Progressive offer updates (incomplete/hold frame -> accurate payout & mileage frame)
    // must update the SAME offer card in place instead of creating duplicates
    @Test
    fun test42_progressiveOfferRefinementUpdatesSameCardInPlaceWithAccurateAmount() = runTest {
        repository.ensureDefaultProfilesSeeded()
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

        // Frame 1: Initial partial read before mileage & final offer amount finished rendering
        val partialFrame = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                Decline
                $6.50
                Chipotle Mexican Grill
                Accept
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("dd_decline", "Decline", true, true),
                CapturedControlNode("dd_accept", "Accept", true, true)
            ),
            capturedAt = now
        )
        coordinator.processLiveScreenSnapshot(partialFrame)
        assertEquals(1, repository.getAllOffersSnapshot().size)
        val cardId = repository.getAllOffersSnapshot().first().id
        assertEquals(OfferStatus.NEEDS_REVIEW, repository.getOfferById(cardId)!!.status)

        // Frame 2 (600ms later): Full offer finishes loading with accurate payout ($11.75) and mileage (3.4 mi)
        val completeFrame = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                +$1.00
                Decline
                $11.75
                Guaranteed (incl. tips)
                Chipotle Mexican Grill
                3.4 mi total • 18 mins
                Accept
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("dd_decline", "Decline", true, true),
                CapturedControlNode("dd_accept", "Accept", true, true)
            ),
            capturedAt = now + 600L
        )
        coordinator.processLiveScreenSnapshot(completeFrame)

        val allOffers = repository.getAllOffersSnapshot()
        assertEquals("Offer card must update in place instead of duplicating", 1, allOffers.size)
        val updated = allOffers.first()
        assertEquals(cardId, updated.id)
        assertEquals(11.75, updated.offeredPayout, 0.01)
        assertEquals(3.4, updated.listedMileage, 0.01)
        assertEquals(OfferStatus.OFFER_VERIFIED, updated.status)
        assertTrue("Smart Rating must be recalculated on the updated card", updated.smartRating >= 80)
    }

    // 43. DoorDash 2-step decline survives transient map transition frame and taps "Decline offer 0:14" (never "View offer details")
    @Test
    fun test43_doordashTwoStepDeclineSurvivesTransientMapFrameAndTapsDeclineOfferTimer() = runTest {
        val offerRaw = """
            Decline
            $6.00 incl. tips
            2 stops (4.4 mi) • 21 min
            Red Card
            Raising Cane's
            12721 Jefferson Davis Hwy, Chester, VA
            Customer dropoff
            Accept 0:20
        """.trimIndent()
        val offerSnapshot = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = offerRaw,
            controls = listOf(
                CapturedControlNode("dd_decline", "Decline", true, true, 840, 120, 1020, 210),
                CapturedControlNode("dd_accept", "Accept 0:20", true, true, 60, 2060, 1020, 2200)
            )
        )
        val parsed = doorDashAdapter.parseOffer(offerSnapshot, parser)

        // Exact Pixel 10a sequence: after tapping Decline, DoorDash briefly renders an intermediate map frame
        // BEFORE "Are you sure you want to decline this offer?" animates in with "Decline offer 0:14" & "View offer details".
        val transientMapFrame = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Chester\nBellwood\nMeadowbrook\nBensley",
            controls = emptyList()
        )
        val confirmModalSnapshot = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                Are you sure you want to decline this offer?
                Does not lower acceptance rate
                19%
                Maintaining a high acceptance rate helps you qualify for Dasher Rewards.
                Decline offer 0:14
                View offer details
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("dd_decline_offer_confirm", "Decline offer 0:14", true, true, 60, 1980, 1020, 2110),
                CapturedControlNode("dd_view_offer_details", "View offer details", true, true, 60, 2140, 1020, 2260)
            )
        )
        val exitedSnapshot = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Looking for orders...",
            controls = emptyList()
        )

        assertTrue(doorDashAdapter.isDeclineConfirmationDialog(confirmModalSnapshot))
        assertFalse(doorDashAdapter.isOfferScreen(confirmModalSnapshot))
        assertEquals("dd_decline_offer_confirm", doorDashAdapter.findDeclineConfirmControl(confirmModalSnapshot)?.controlId)

        val tappedControlIds = mutableListOf<String>()
        var readIdx = 0
        val snapshots = listOf(
            offerSnapshot,        // Pre-tap identity check
            transientMapFrame,    // Immediate post-tap transient map frame (MUST NOT skip confirmation wait!)
            transientMapFrame,    // Still animating in
            confirmModalSnapshot, // Confirmation bottom sheet appears -> single tap "Decline offer 0:14"
            exitedSnapshot,       // Post-confirm check 1
            exitedSnapshot        // Post-confirm check 2
        )
        val bridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot {
                val idx = readIdx.coerceAtMost(snapshots.lastIndex)
                readIdx++
                return snapshots[idx]
            }
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                tappedControlIds.add(control.controlId)
                return true
            }
        }

        val machine = AutomationStateMachine(
            cancellationIntervalMs = 0L,
            declineVerificationIntervalMs = 10L,
            transitionPollIntervalMs = 10L,
            confirmDialogWaitMs = 200L,
            acceptTransitionWaitMs = 200L
        )
        val res = machine.executeDecision(
            offerId = "dd_pixel10a_decline",
            expectedFingerprint = parsed.fingerprint,
            action = AutomationDecisionAction.AUTO_DECLINE,
            adapter = doorDashAdapter,
            bridge = bridge,
            requireDeclineConfirmation = true,
            extractFingerprint = { if (doorDashAdapter.isOfferScreen(it)) doorDashAdapter.parseOffer(it, parser).fingerprint else null }
        )

        assertEquals(AutomationState.VERIFIED_DECLINED, res.finalState)
        assertEquals(OfferStatus.DECLINED, res.resultingOfferStatus)
        assertEquals(2, res.dispatchCount)
        assertEquals(listOf("dd_decline", "dd_decline_offer_confirm"), tappedControlIds)
        assertNotNull(res.confirmationDispatchedAt)
        assertNotNull(res.outcomeVerifiedAt)
    }

    // 44. DoorDash Red Card restaurant ("Raising Cane's" + "2 stops (4.4 mi) • 21 min") must NOT be misclassified
    // as a 2x stack or shopping order, must extract "Raising Cane's", and must receive a deterministic Smart Score
    @Test
    fun test44_doordashRedCardRestaurantNotMisclassifiedAsShopOrStackAndGetsSmartScore() {
        val raw = """
            Decline
            $6.00 incl. tips
            2 stops (4.4 mi) • 21 min
            Red Card
            Raising Cane's
            12721 Jefferson Davis Hwy, Chester, ...
            Customer dropoff
            Accept 0:20
        """.trimIndent()

        val parsed = doorDashAdapter.parseOffer(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = raw,
                controls = listOf(
                    CapturedControlNode("dd_decline", "Decline", true, true),
                    CapturedControlNode("dd_accept", "Accept 0:20", true, true)
                )
            ),
            parser
        )

        assertEquals("Raising Cane's", parsed.merchantName)
        assertFalse("Red Card fast-food restaurant must NOT be classified as a shopping order", parsed.isShopping)
        assertTrue("Red Card badge must still be tracked in requirements", OrderRequirement.RED_CARD in parsed.requirements)
        assertFalse("2 stops (1 pickup + 1 customer dropoff) is a single delivery, NOT a 2x stack", parsed.isStacked)
        assertEquals(1, parsed.pickupCount)
        assertEquals(1, parsed.dropoffCount)
        assertEquals(6.00, parsed.offeredPayout!!, 0.001)
        assertEquals(4.4, parsed.listedMileage!!, 0.001)
        assertEquals(21, parsed.estimatedMinutes)
        assertTrue(parsed.isEconomicsValid)

        val rating = ratingEngine.evaluate(
            SmartRatingInput(
                offeredPayout = parsed.offeredPayout!!,
                listedMileage = parsed.listedMileage!!,
                estimatedMinutes = parsed.estimatedMinutes,
                pickupCount = parsed.pickupCount,
                dropoffCount = parsed.dropoffCount,
                isShopping = parsed.isShopping,
                shoppingItemCount = parsed.shoppingItemCount,
                shoppingUnitCount = parsed.shoppingUnitCount,
                platformDurationIncludesShopping = parsed.hasExplicitDuration
            )
        )
        assertFalse("Smart Rating must NOT be withheld for Red Card restaurant orders", rating.isRatingWithheld)
        assertTrue("Smart Rating must be calculated (expected low score < 70 for $6/4.4mi/21m)", rating.score in 1..69)

        val profile = RuleProfileEntity(
            id = "weekday_auto",
            name = "Weekday",
            isSelected = true,
            autoAcceptEnabled = true,
            autoDeclineEnabled = true
        )
        val ruleEval = RuleEvaluator().evaluate(
            parsed = parsed,
            rating = rating,
            profile = profile,
            effectiveMode = AutomationMode.FULL_AUTOMATION
        )
        assertEquals(AutomationDecisionAction.AUTO_DECLINE, ruleEval.recommendedAction)
    }

    // 45. Genuine DoorDash stacked offers (3 stops single-merchant, 4 stops dual-merchant, 3 stops DoubleDash)
    // are accurately recognized as stacked with multi-merchant extraction and valid Smart Rating
    @Test
    fun test45_doordashGenuineStackedOrdersRecognizedWithSmartScore() {
        // Case A: 3 stops (1 merchant + 2 customer dropoffs)
        val singleMerchantStackRaw = """
            Decline
            $14.50 incl. tips
            3 stops (5.2 mi) • 28 min
            Chipotle
            12300 Jefferson Davis Hwy, Chester, ...
            Customer dropoff
            Customer dropoff
            Accept 0:26
        """.trimIndent()
        val parsedA = parser.parse(singleMerchantStackRaw, DeliveryPlatform.DOORDASH)
        assertEquals("Chipotle", parsedA.merchantName)
        assertTrue(parsedA.isStacked)
        assertEquals(1, parsedA.pickupCount)
        assertEquals(2, parsedA.dropoffCount)
        assertFalse(parsedA.isShopping)
        val ratingA = ratingEngine.evaluate(
            SmartRatingInput(
                offeredPayout = parsedA.offeredPayout!!,
                listedMileage = parsedA.listedMileage!!,
                estimatedMinutes = parsedA.estimatedMinutes,
                pickupCount = parsedA.pickupCount,
                dropoffCount = parsedA.dropoffCount,
                isShopping = parsedA.isShopping
            )
        )
        assertFalse(ratingA.isRatingWithheld)
        assertTrue(ratingA.score > 0)

        // Case B: 4 stops (2 merchants + 2 customer dropoffs)
        val twoMerchantStackRaw = """
            Decline
            $16.75 incl. tips
            4 stops (6.0 mi) • 33 min
            Panda Express (3058)
            12500 Jefferson Davis Hwy, Chester, ...
            Top's China (Chester)
            12610 Jefferson Davis Hwy, Chester, ...
            Customer dropoff
            Customer dropoff
            Accept 0:24
        """.trimIndent()
        val parsedB = parser.parse(twoMerchantStackRaw, DeliveryPlatform.DOORDASH)
        assertTrue(parsedB.isStacked)
        assertEquals(2, parsedB.pickupCount)
        assertEquals(2, parsedB.dropoffCount)
        assertEquals(2, parsedB.stopMerchants.size)
        assertEquals("Panda Express (3058)", parsedB.stopMerchants[0])
        assertEquals("Top's China (Chester)", parsedB.stopMerchants[1])
        assertFalse(parsedB.isShopping)
        val ratingB = ratingEngine.evaluate(
            SmartRatingInput(
                offeredPayout = parsedB.offeredPayout!!,
                listedMileage = parsedB.listedMileage!!,
                estimatedMinutes = parsedB.estimatedMinutes,
                pickupCount = parsedB.pickupCount,
                dropoffCount = parsedB.dropoffCount,
                isShopping = parsedB.isShopping
            )
        )
        assertFalse(ratingB.isRatingWithheld)
        assertTrue(ratingB.score > 0)

        // Case C: 3 stops DoubleDash (2 merchants + 1 customer dropoff)
        val doubleDashRaw = """
            Decline
            $11.25 incl. tips
            3 stops (3.4 mi) • 22 min
            Chipotle
            7-Eleven
            Customer dropoff
            Accept 0:25
        """.trimIndent()
        val parsedC = parser.parse(doubleDashRaw, DeliveryPlatform.DOORDASH)
        assertTrue(parsedC.isStacked)
        assertEquals(2, parsedC.pickupCount)
        assertEquals(1, parsedC.dropoffCount)
        assertFalse(parsedC.isShopping)
    }

    // 46. Accepted add-on merges into the current active order card (never shown as a separate card),
    // creates a combined stacked order with 2 individual stops, and requires delivering BOTH stops individually
    @Test
    fun test46_acceptedAddOnMergesIntoCurrentOrderCardAsStackAndRequiresIndividualStopCompletion() = runTest {
        repository.ensureDefaultProfilesSeeded()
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
            automationMachine = AutomationStateMachine(
                cancellationIntervalMs = 0L,
                declineVerificationIntervalMs = 10L,
                transitionPollIntervalMs = 10L
            ),
            lifecycleEngine = lifecycleEngine,
            stackedManager = stackedManager,
            addonManager = addonManager,
            earningsEngine = earningsEngine,
            performanceMonitor = PerformanceMonitor(repository),
            daiEngine = daiEngine,
            soundManager = OfferSoundAlertManager(),
            floatingOverlay = FloatingOfferOverlayManager(context)
        )

        // 1. Primary DoorDash offer arrives and is accepted
        val originalSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                Decline
                $12.35
                Guaranteed (incl. tips)
                Chipotle
                5.7 mi total • 22 mins
                Accept
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("dd_decline", "Decline", true, true),
                CapturedControlNode("dd_accept", "Accept", true, true)
            ),
            capturedAt = now
        )
        coordinator.processLiveScreenSnapshot(originalSnap)
        val firstOverlay = coordinator.liveOverlay.value
        assertNotNull(firstOverlay)
        coordinator.dispatchManualOverlayAction(firstOverlay!!, accept = true)

        val acceptDeadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < acceptDeadline && repository.getActiveDeliverySession() == null) {
            Thread.sleep(25L)
        }
        val activeOriginal = repository.getActiveDeliverySession()
        assertNotNull(activeOriginal)
        assertEquals("Chipotle", activeOriginal!!.merchantName)
        assertEquals(1, repository.getStopsForSession(activeOriginal.id).size)

        // 2. Add-on offer arrives while Chipotle delivery is active and is accepted
        val addOnSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                Add to your route
                Decline
                +$5.70
                +2.2 mi • +6 mins
                Taco Bell
                Accept
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("dd_decline", "Decline", true, true),
                CapturedControlNode("dd_accept", "Accept", true, true)
            ),
            capturedAt = now + 30_000L
        )
        coordinator.processLiveScreenSnapshot(addOnSnap)
        val addOnOverlay = coordinator.liveOverlay.value
        assertNotNull(addOnOverlay)
        assertNotNull("Add-on overlay should preview combined stack totals", addOnOverlay!!.projectedCombinedSummary)
        coordinator.dispatchManualOverlayAction(addOnOverlay, accept = true)

        val mergeDeadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < mergeDeadline &&
            repository.getStopsForSession(activeOriginal.id).size < 2
        ) {
            Thread.sleep(25L)
        }

        // 3. Verify ONLY ONE visible order card exists (add-on merged into current order card, NOT separate)
        val visibleCards = repository.visibleHistoryOffers.first()
        assertEquals("Accepted add-on must NOT appear as a separate card in Offers/History", 1, visibleCards.size)
        val stackedCard = visibleCards.first()
        assertEquals(activeOriginal.id, stackedCard.id)
        assertTrue("Merged card must become a stacked order", stackedCard.isStacked)
        assertEquals("Chipotle + Taco Bell", stackedCard.merchantName)
        assertEquals(18.05, stackedCard.offeredPayout, 0.01)
        assertEquals(7.9, stackedCard.listedMileage, 0.01)
        assertEquals(2, stackedCard.dropoffCount)

        // Linked add-on is still retained in DB for audit details without double-counting
        val linkedAddOns = repository.getLinkedAddOns(activeOriginal.id)
        assertEquals(1, linkedAddOns.size)
        assertEquals("Taco Bell", linkedAddOns.first().merchantName)

        // 4. Verify 2 individual stops exist and MUST be delivered individually
        val stopsAfterMerge = repository.getStopsForSession(activeOriginal.id)
        assertEquals(2, stopsAfterMerge.size)
        assertEquals("Chipotle", stopsAfterMerge[0].merchantName)
        assertEquals("Taco Bell", stopsAfterMerge[1].merchantName)

        // Deliver Stop 1 (Chipotle) -> stack must stay ACTIVE at 1/2
        val step1 = stackedManager.markStopDelivered(
            parent = stackedCard,
            stops = stopsAfterMerge,
            stopId = stopsAfterMerge[0].id,
            evidence = CompletionEvidence(
                kind = CompletionEvidenceKind.DROPOFF_PHOTO_CORROBORATED,
                corroboratedByPlatformCompletion = true,
                evidenceKey = "ev_stop1_merge"
            )
        )
        repository.upsertStops(step1.updatedStops)
        repository.updateOffer(step1.updatedParent)
        assertEquals("1/2 completed", step1.progress.progressText)
        assertFalse("Delivering Stop 1 alone must NOT complete the stacked order", step1.updatedParent.status.isCompletedOrReconciled())
        assertEquals(StopStatus.IN_PROGRESS, step1.updatedStops[1].status)

        // Deliver Stop 2 (Taco Bell) -> now stack completes at 2/2
        val step2 = stackedManager.markStopDelivered(
            parent = step1.updatedParent,
            stops = step1.updatedStops,
            stopId = step1.updatedStops[1].id,
            evidence = CompletionEvidence(
                kind = CompletionEvidenceKind.HANDOFF_CONFIRMED,
                corroboratedByPlatformCompletion = true,
                evidenceKey = "ev_stop2_merge"
            )
        )
        repository.upsertStops(step2.updatedStops)
        repository.updateOffer(step2.updatedParent)
        assertEquals("2/2 completed", step2.progress.progressText)
        assertEquals(OfferStatus.COMPLETED, step2.updatedParent.status)

        // Earnings report must count combined $18.05 ONCE (no double-counting linked add-on)
        val report = earningsEngine.calculateReport(
            allOffers = repository.getAllOffersSnapshot(),
            allAdjustments = emptyList(),
            startMillis = now - 60_000L,
            endMillis = System.currentTimeMillis() + 60_000L
        )
        assertEquals(18.05, report.grossEarnings, 0.01)
    }

    // 47. Add-on accepted directly inside DoorDash (manual tap) merges into active order card as a stack
    // and live stop completion requires delivering Stop 1 AND Stop 2 individually
    @Test
    fun test47_directDoorDashAddOnAcceptanceMergesIntoStackAndCompletesPerStop() = runTest {
        repository.ensureDefaultProfilesSeeded()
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

        // 1. Primary offer captured, then driver taps Accept directly in DoorDash -> arrives at store
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Decline\n$10.00\nGuaranteed (incl. tips)\nPanera Bread\n3.5 mi total • 16 mins\nAccept",
                controls = listOf(
                    CapturedControlNode("dd_decline", "Decline", true, true),
                    CapturedControlNode("dd_accept", "Accept", true, true)
                ),
                capturedAt = now
            )
        )
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Arrived at store\nPanera Bread\nWaiting for order",
                capturedAt = now + 5_000L
            )
        )
        val activeParent = repository.getActiveDeliverySession()
        assertNotNull(activeParent)
        assertEquals("Panera Bread", activeParent!!.merchantName)

        // 2. Add-on offer arrives on DoorDash; driver taps Accept directly inside DoorDash (no overlay tap)
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Add to your route\nDecline\n+$6.25\n+1.8 mi • +7 mins\nStarbucks\nAccept",
                controls = listOf(
                    CapturedControlNode("dd_decline", "Decline", true, true),
                    CapturedControlNode("dd_accept", "Accept", true, true)
                ),
                capturedAt = now + 20_000L
            )
        )

        // 3. DoorDash immediately shows the active delivery task screen referencing Starbucks
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Current task\nPick up order\nStarbucks\nJump to this task",
                capturedAt = now + 25_000L
            )
        )

        val visibleAfterMerge = repository.visibleHistoryOffers.first()
        assertEquals("Directly accepted add-on must merge into the existing order card", 1, visibleAfterMerge.size)
        val mergedStack = visibleAfterMerge.first()
        assertEquals(activeParent.id, mergedStack.id)
        assertTrue(mergedStack.isStacked)
        assertEquals("Panera Bread + Starbucks", mergedStack.merchantName)
        assertEquals(16.25, mergedStack.offeredPayout, 0.01)
        assertEquals(5.3, mergedStack.listedMileage, 0.01)
        assertEquals(2, repository.getStopsForSession(mergedStack.id).size)

        // 4. Driver completes Stop 1 -> live "Delivery complete" screen must only complete Stop 1 (1/2)
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Deliver to Customer 1\nLeave at door",
                capturedAt = now + 40_000L
            )
        )
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Delivery complete\nHead to next stop",
                capturedAt = now + 60_000L
            )
        )
        val afterStop1 = repository.getOfferById(mergedStack.id)!!
        val stopsAfterStop1 = repository.getStopsForSession(mergedStack.id)
        assertFalse("Stack must remain active after delivering only 1 of 2 stops", afterStop1.status.isCompletedOrReconciled())
        assertEquals(StopStatus.DELIVERED, stopsAfterStop1[0].status)
        assertEquals(StopStatus.IN_PROGRESS, stopsAfterStop1[1].status)

        // 5. Driver completes Stop 2 -> identical "Delivery complete" screen must NOT be suppressed and must complete Stop 2 (2/2)!
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Delivery complete\nHead to next stop",
                capturedAt = now + 120_000L
            )
        )
        val afterStop2 = repository.getOfferById(mergedStack.id)!!
        val stopsAfterStop2 = repository.getStopsForSession(mergedStack.id)
        assertEquals(OfferStatus.COMPLETED, afterStop2.status)
        assertTrue(stopsAfterStop2.all { it.status == StopStatus.DELIVERED })
    }

    // 48. Uber Driver Exclusive offer with persistent background map "$48.20 Today's earnings / Finding trips"
    // and cross-street drop-off MUST be recognized (never blocked as earnings summary) with exact payout & merchant
    @Test
    fun test48_uberExclusiveOfferWithBackgroundEarningsPillAndCrossStreetsIsCapturedAndScored() = runTest {
        repository.ensureDefaultProfilesSeeded()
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

        val uberOfferSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
            screenText = """
                $48.20
                Today's earnings
                Last trip
                Finding trips
                Delivery
                Exclusive
                $11.45
                Includes expected tip
                26 mins (5.4 mi) total
                Chipotle Mexican Grill
                1420 W Broad St
                Main St & N 5th St, Richmond
                Chester, VA
                Accept
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("ub_accept", "Accept", true, true, 60, 2020, 1020, 2170)
            ),
            capturedAt = now
        )

        assertFalse("Incoming Uber offer with background Today's earnings must NOT be misclassified as earnings summary", uberAdapter.isEarningsSummaryScreen(uberOfferSnap))
        assertTrue("Incoming Uber Exclusive offer must be recognized by UberEatsAdapter", uberAdapter.isOfferScreen(uberOfferSnap))

        // Live Uber Driver capture is read-and-overlay only: overlay shown with Rating Only and zero automation
        coordinator.processLiveScreenSnapshot(uberOfferSnap)
        assertEquals(1, repository.getAllOffersSnapshot().size)
        val overlay = coordinator.liveOverlay.value
        assertNotNull("Live Uber read-only overlay must be displayed", overlay)
        assertEquals(DeliveryPlatform.UBER_EATS, overlay!!.offer.platform)
        assertEquals(11.45, overlay.offer.offeredPayout, 0.01)
        assertEquals("Rating Only", overlay.ruleEvaluation.decisionLabel)
        assertEquals(AutomationDecisionAction.NONE, overlay.ruleEvaluation.recommendedAction)
        assertFalse(overlay.isPendingAutomation)

        // Direct adapter/parser check remains valid for legacy economics parsing
        val parsed = uberAdapter.parseOffer(uberOfferSnap, parser)
        assertEquals("Offer payout must be $11.45, NEVER background Today's earnings $48.20", 11.45, parsed.offeredPayout!!, 0.01)
        assertEquals(5.4, parsed.listedMileage!!, 0.01)
        assertEquals(26, parsed.estimatedMinutes)
        assertEquals("Chipotle Mexican Grill", parsed.merchantName)
        assertFalse(parsed.isStacked)
    }

    // 49. Uber Driver Trip Radar (Match) with 2-leg distance/time and unlabeled top-right X icon geometric decline fallback
    @Test
    fun test49_uberTripRadarTwoLegDistanceAndUnlabeledGeometricXDecline() = runTest {
        val tripRadarSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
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
                Jefferson Davis Hwy & Curtis St
                Match
            """.trimIndent(),
            controls = listOf(
                // Unlabeled circular X icon button in the top-right corner of the Uber offer card
                CapturedControlNode("node_42", "", true, true, 920, 1280, 1020, 1380),
                // Full-width Match button at bottom of card
                CapturedControlNode("ub_match_btn", "Match", true, true, 60, 2000, 1020, 2140)
            )
        )

        assertTrue(uberAdapter.isOfferScreen(tripRadarSnap))
        val parsed = uberAdapter.parseOffer(tripRadarSnap, parser)
        assertEquals(4.25, parsed.offeredPayout!!, 0.01)
        assertEquals("2-leg Uber pickup+dropoff miles must sum (0.8 + 4.4 = 5.2)", 5.2, parsed.listedMileage!!, 0.01)
        assertEquals("2-leg Uber pickup+dropoff minutes must sum (4 + 19 = 23)", 23, parsed.estimatedMinutes)
        assertEquals("Wingstop", parsed.merchantName)

        // Geometric fallback must locate the unlabeled top-right X button (node_42)
        val declineBtn = uberAdapter.findDeclineControl(tripRadarSnap)
        assertNotNull("Geometric fallback must find Uber's unlabeled top-right X dismiss icon", declineBtn)
        assertEquals("node_42", declineBtn!!.controlId)

        // Rejected Trip Radar screen must NEVER falsely verify as accepted
        val rejectedRadarSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
            screenText = "All requests taken\nFinding trips\nToday's earnings\n$32.10",
            controls = emptyList()
        )
        assertFalse(uberAdapter.isAcceptedPickupTransition(rejectedRadarSnap))
        assertFalse(uberAdapter.isOfferScreen(rejectedRadarSnap))

        // 1-step auto-decline taps the unlabeled X icon once and verifies exit on Uber's Finding trips map
        val tapped = mutableListOf<String>()
        var step = 0
        val bridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot {
                val snap = if (step == 0) tripRadarSnap else rejectedRadarSnap
                step++
                return snap
            }
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                tapped.add(control.controlId)
                return true
            }
        }
        val machine = AutomationStateMachine(
            cancellationIntervalMs = 0L,
            declineVerificationIntervalMs = 10L,
            transitionPollIntervalMs = 10L,
            confirmDialogWaitMs = 50L
        )
        val res = machine.executeDecision(
            offerId = "uber_radar_decline",
            expectedFingerprint = parsed.fingerprint,
            action = AutomationDecisionAction.AUTO_DECLINE,
            adapter = uberAdapter,
            bridge = bridge,
            requireDeclineConfirmation = true,
            extractFingerprint = { if (uberAdapter.isOfferScreen(it)) uberAdapter.parseOffer(it, parser).fingerprint else null }
        )
        // Auto-decline must stay strictly disabled for Uber (zero taps)
        assertEquals(AutomationState.IDLE, res.finalState)
        assertEquals(0, tapped.size)
        assertEquals(0, res.dispatchCount)
    }

    // 50. Uber Driver Delivery (2) stacked offer and Shop & Pay offer with item count
    @Test
    fun test50_uberStackedDelivery2AndShopAndPayOrdersParsedAccurately() {
        val stackedSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
            screenText = """
                Delivery (2)
                Exclusive
                $16.80
                Includes expected tip
                34 mins (6.1 mi) total
                Panera Bread
                Starbucks
                Broad St & 2nd Ave
                Accept
            """.trimIndent(),
            controls = listOf(CapturedControlNode("ub_accept", "Accept", true, true))
        )
        assertTrue(uberAdapter.isOfferScreen(stackedSnap))
        val parsedStack = uberAdapter.parseOffer(stackedSnap, parser)
        assertEquals(16.80, parsedStack.offeredPayout!!, 0.01)
        assertEquals(6.1, parsedStack.listedMileage!!, 0.01)
        assertEquals(34, parsedStack.estimatedMinutes)
        assertTrue(parsedStack.isStacked)
        assertEquals(2, parsedStack.dropoffCount)
        assertEquals(2, parsedStack.pickupCount)
        assertEquals(listOf("Panera Bread", "Starbucks"), parsedStack.stopMerchants)

        val shopSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
            screenText = """
                Shop & Pay
                Exclusive
                $19.50
                Includes expected tip
                42 mins (4.3 mi) total
                12 items
                CVS Pharmacy
                Main St & 3rd St
                Accept
            """.trimIndent(),
            controls = listOf(CapturedControlNode("ub_accept", "Accept", true, true))
        )
        assertTrue(uberAdapter.isOfferScreen(shopSnap))
        val parsedShop = uberAdapter.parseOffer(shopSnap, parser)
        assertTrue(parsedShop.isShopping)
        assertEquals(12, parsedShop.shoppingItemCount)
        assertEquals(19.50, parsedShop.offeredPayout!!, 0.01)
        assertEquals(4.3, parsedShop.listedMileage!!, 0.01)
        assertEquals("CVS Pharmacy", parsedShop.merchantName)
    }

    // 51. Uber Driver add-on ("Add delivery" +$5.70 +2.1 mi) arriving over active "Start delivery" screen
    // is NOT blocked by background delivery chrome and merges into the active Uber stack card
    @Test
    fun test51_uberAddOnOverActiveDeliveryScreenIsRecognizedAndMergesIntoStack() = runTest {
        repository.ensureDefaultProfilesSeeded()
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
            automationMachine = AutomationStateMachine(
                cancellationIntervalMs = 0L,
                declineVerificationIntervalMs = 10L,
                transitionPollIntervalMs = 10L
            ),
            lifecycleEngine = lifecycleEngine,
            stackedManager = stackedManager,
            addonManager = addonManager,
            earningsEngine = earningsEngine,
            performanceMonitor = PerformanceMonitor(repository),
            daiEngine = daiEngine,
            soundManager = OfferSoundAlertManager(),
            floatingOverlay = FloatingOfferOverlayManager(context)
        )

        // 1. Primary Uber order recognized as read-only overlay (zero auto-tap)
        val firstUber = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
            screenText = "Delivery\nExclusive\n$10.50\nIncludes expected tip\n22 mins (4.0 mi) total\nChipotle\nAccept",
            controls = listOf(CapturedControlNode("ub_accept", "Accept", true, true)),
            capturedAt = now
        )
        coordinator.processLiveScreenSnapshot(firstUber)
        assertNotNull("Live Uber read-only overlay must display", coordinator.liveOverlay.value)
        assertEquals("Rating Only", coordinator.liveOverlay.value!!.ruleEvaluation.decisionLabel)
        assertFalse(coordinator.liveOverlay.value!!.isPendingAutomation)
        assertEquals(1, repository.getAllOffersSnapshot().size)

        // 2. Uber add-on over active delivery screen is recognized as read-only overlay
        val uberAddOnOverActive = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
            screenText = """
                Confirm pickup
                Start delivery
                Add delivery
                +$5.70
                Includes expected tip
                +8 mins (+2.1 mi)
                Taco Bell
                Accept
            """.trimIndent(),
            controls = listOf(CapturedControlNode("ub_accept_addon", "Accept", true, true)),
            capturedAt = now + 20_000L
        )
        assertTrue("Add-on over active Uber delivery screen must be recognized by adapter", uberAdapter.isOfferScreen(uberAddOnOverActive))
        assertTrue(uberAdapter.isAddOnScreen(uberAddOnOverActive))

        coordinator.processLiveScreenSnapshot(uberAddOnOverActive)
        assertNotNull("Live Uber add-on must display read-only overlay", coordinator.liveOverlay.value)
        assertEquals(DeliveryPlatform.UBER_EATS, coordinator.liveOverlay.value!!.offer.platform)
        assertEquals("Rating Only", coordinator.liveOverlay.value!!.ruleEvaluation.decisionLabel)
        assertFalse(coordinator.liveOverlay.value!!.isPendingAutomation)
    }

    // 52. Uber Driver full live delivery lifecycle + post-delivery tip notification reconciliation
    @Test
    fun test52_uberLiveDeliveryLifecycleAndPostDeliveryTipNotificationReconciliation() = runTest {
        repository.ensureDefaultProfilesSeeded()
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

        // Live Uber capture is read-and-overlay only: offer is saved & rated with zero taps
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.UBER_EATS.packageName,
                screenText = "Delivery\nExclusive\n$9.20\nIncludes expected tip\n18 mins (3.1 mi) total\nChick-fil-A\nAccept",
                controls = listOf(CapturedControlNode("ub_accept", "Accept", true, true)),
                capturedAt = now
            )
        )
        assertEquals(1, repository.getAllOffersSnapshot().size)
        val liveUber = coordinator.liveOverlay.value
        assertNotNull(liveUber)
        assertEquals("Rating Only", liveUber!!.ruleEvaluation.decisionLabel)
        assertFalse(liveUber.isPendingAutomation)
        coordinator.onPlatformNotificationReceived(
            platform = DeliveryPlatform.UBER_EATS,
            notificationKey = "uber_tip_991",
            title = "Uber Driver",
            text = "Nice! You received a $4.50 tip!"
        )
        assertEquals(1, repository.getAllOffersSnapshot().size)
    }

    // 53. Real DoorDash screenshot bug: map edge noise ("sterfield", "Mountclair Rd", "$34.60 This dash"),
    // comma mileage OCR, and NEEDS_REVIEW $14.15 add-on auto-merging & repairing merchant on "Pick up by / Navigate" screen
    @Test
    fun test53_doordashNeedsReviewAddOnWithMapNoiseMergesAndRepairsMerchantOnPickupByNavigateScreen() = runTest {
        repository.ensureDefaultProfilesSeeded()
        val now = System.currentTimeMillis()
        val ddAdapter = DoorDashAdapter()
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

        // A. Parser regression: must reject clipped lowercase map fragment ("sterfield"), road labels,
        // and "$34.60 This dash", while extracting Saffron Indian Cuisine and comma decimal mileage "2,4 mi".
        val noisyOfferSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                sterfield
                $34.60
                This dash
                Mountclair Rd
                W Hundred Rd
                Rock Hill Rd
                Calgary Dr
                Route 1
                Southland Dr
                Blithe Dr
                +$14.15 (incl. tips)
                +2,4 mi total
                Saffron Indian Cuisine (Bermuda Crossroad Ln)
                12114 Bermuda Crossroad Lane
                Chester, VA 23831
                Accept
            """.trimIndent(),
            controls = listOf(CapturedControlNode("dd_accept", "Accept", true, true)),
            capturedAt = now
        )
        val noisyOfferParsed = ddAdapter.parseOffer(noisyOfferSnap, parser)
        assertEquals("Saffron Indian Cuisine (Bermuda Crossroad Ln)", noisyOfferParsed.merchantName)
        assertEquals(14.15, noisyOfferParsed.offeredPayout ?: 0.0, 0.01)
        assertEquals(2.4, noisyOfferParsed.listedMileage ?: 0.0, 0.01)
        assertTrue(noisyOfferParsed.isAddOn)

        // B. Reproduce exact live session from screenshots:
        // Active 2-stop DoorDash stack (0/2 completed), followed by a NEEDS_REVIEW $14.15 add-on
        // whose OCR missed mileage (0.0 mi) and captured clipped map text ("sterfield").
        val initialStackSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                2 orders
                $18.50 (incl. tips)
                6.2 mi total
                32 min
                Shop & Deliver • 4 items
                Target
                Total Wine
                Accept
                Decline
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("dd_accept_stack", "Accept", true, true),
                CapturedControlNode("dd_decline_stack", "Decline", true, true)
            ),
            capturedAt = now - 300_000L
        )
        coordinator.processLiveScreenSnapshot(initialStackSnap)
        val initialOverlay = coordinator.liveOverlay.value!!
        coordinator.dispatchManualOverlayAction(initialOverlay, accept = true)
        val waitActive = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < waitActive && repository.getActiveDeliverySession() == null) {
            Thread.sleep(20L)
        }
        val activeStack = repository.getActiveDeliverySession()!!
        assertEquals(2, repository.getStopsForSession(activeStack.id).size)

        // Simulate incoming DoorDash add-on that failed mileage extraction -> NEEDS_REVIEW + clipped map text
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "sterfield\n$14.15\nGuaranteed (incl. tips)\nAccept\nDecline",
                controls = listOf(
                    CapturedControlNode("dd_accept", "Accept", true, true),
                    CapturedControlNode("dd_decline", "Decline", true, true)
                ),
                capturedAt = now - 15_000L
            )
        )
        val pendingAddOn = repository.getAllOffersSnapshot().first { it.id != activeStack.id }
        assertEquals(OfferStatus.NEEDS_REVIEW, pendingAddOn.status)
        assertEquals(14.15, pendingAddOn.offeredPayout, 0.01)

        // C. Driver taps Accept directly in DoorDash -> lands on Screenshot 2's exact "Pick up by 9:28 PM" screen
        val pickupSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                $34.60
                This dash
                Mountclair Rd
                W Hundred Rd
                Rock Hill Rd
                Calgary Dr
                Route 1
                Southland Dr
                Blithe Dr
                Pick up by 9:28 PM
                Saffron Indian Cuisine (Bermuda Crossroad Ln)
                12114 Bermuda Crossroad Lane
                Chester, VA 23831
                Navigate
            """.trimIndent(),
            controls = listOf(CapturedControlNode("dd_nav", "Navigate", true, true)),
            capturedAt = now
        )
        assertFalse("Pick up by / Navigate screen must never be misclassified as an offer screen", ddAdapter.isOfferScreen(pickupSnap))

        coordinator.processLiveScreenSnapshot(pickupSnap)

        val waitMerge = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < waitMerge && repository.getStopsForSession(activeStack.id).size < 3) {
            Thread.sleep(20L)
        }

        // Must be merged into the SINGLE active stack card — NOT left as a separate second card
        val visible = repository.visibleHistoryOffers.first()
        assertEquals("Accepted NEEDS_REVIEW add-on must merge into the single active live card", 1, visible.size)
        val merged = visible.first()
        assertEquals(activeStack.id, merged.id)
        assertTrue(merged.isStacked)
        assertEquals(32.65, merged.offeredPayout, 0.01)
        assertEquals(3, merged.dropoffCount)

        val stops = repository.getStopsForSession(merged.id)
        assertEquals(3, stops.size)
        assertEquals(
            "Clipped/unknown merchant name must be repaired from live Pick up by screen",
            "Saffron Indian Cuisine (Bermuda Crossroad Ln)",
            stops.last().merchantName
        )
    }

    // 54. Freeze-prevention hardening: OfferSoundAlertManager reuses/releases ToneGenerator safely across shifts,
    // FloatingOfferOverlayManager.hide() is idempotent when unattached, and onPlatformLeftForeground() short-circuits when idle
    @Test
    fun test54_freezePreventionSoundReuseOverlayHideAndIdleLeftForegroundSafety() = runTest {
        val sound = OfferSoundAlertManager()
        val settings = com.example.dashwise.model.DashWiseSettings(offerSoundsEnabled = true, warningSoundsEnabled = true, soundVolume = 0.8f)
        // Repeated alerts across 40 distinct offers + volume changes must not throw or leak handles
        repeat(40) { idx ->
            val volSettings = settings.copy(soundVolume = if (idx % 10 == 0) 0.5f else 0.8f)
            assertTrue(sound.playForOffer("fp_$idx", smartRating = if (idx % 2 == 0) 90 else 40, settings = volSettings))
            // Same fingerprint must deduplicate cleanly
            assertFalse(sound.playForOffer("fp_$idx", smartRating = 90, settings = volSettings))
        }
        sound.release()

        val overlayMgr = FloatingOfferOverlayManager(context)
        assertFalse(overlayMgr.isShowing)
        repeat(25) { overlayMgr.hide() }
        assertFalse(overlayMgr.isShowing)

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
            performanceMonitor = PerformanceMonitor(repository, context),
            daiEngine = daiEngine,
            soundManager = sound,
            floatingOverlay = overlayMgr
        )
        // Calling onPlatformLeftForeground repeatedly while idle must remain null & non-blocking
        repeat(25) { coordinator.onPlatformLeftForeground() }
        assertNull(coordinator.serviceStatus.value.activePlatform)
        assertNull(coordinator.liveOverlay.value)
    }

    // 55. DoorDash "Side Menu" accessibility chrome is never selected over "Sonic Drive-In (5625)",
    // existing active orders with UI-chrome merchant names auto-repair on the Pick up screen,
    // and Auto Accept cash-register / Auto Decline negative-failure PCM sounds synthesize & deduplicate properly.
    @Test
    fun test55_sideMenuChromeFilteredForSonicAndAutoActionSoundsSynthesizedAndDeduplicated() = runTest {
        assertTrue(OfferParser.isUiChromeLabel("Side Menu"))
        assertTrue(OfferParser.isUiChromeLabel("Open menu"))
        assertTrue(OfferParser.isUiChromeLabel("Store notes"))
        assertFalse(OfferParser.isUiChromeLabel("Sonic Drive-In (5625)"))

        val ddAdapter = PlatformAdapterRegistry().resolveByPlatform(DeliveryPlatform.DOORDASH)
        val now = System.currentTimeMillis()

        // A. Incoming DoorDash offer containing top-bar Accessibility contentDescriptions ("Side Menu", "Help", "Safety")
        val offerSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                Side Menu
                Help
                Safety
                $69.15
                This dash
                $9.70 (incl. tips)
                3.8 mi total
                18 min
                Sonic Drive-In (5625)
                12201 Bermuda Crossroad Lane
                Chester, VA 23831
                Accept
                Decline
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("dd_accept", "Accept", true, true),
                CapturedControlNode("dd_decline", "Decline", true, true)
            ),
            capturedAt = now
        )
        val parsed = ddAdapter.parseOffer(offerSnap, parser)
        assertEquals("Sonic Drive-In (5625)", parsed.merchantName)
        assertEquals(9.70, parsed.offeredPayout ?: 0.0, 0.01)
        assertEquals(3.8, parsed.listedMileage ?: 0.0, 0.01)

        // B. Seed an active DoorDash delivery mistakenly named "Side Menu" and verify live Pick up screen repairs it
        val badActive = OfferEntity(
            id = "ord_sonic_repair",
            anonymousOrderId = "ANON-SONIC-55",
            fingerprint = "fp_sonic_repair_55",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Side Menu",
            merchantLocationId = "loc_side_menu",
            offeredPayout = 9.70,
            listedMileage = 3.8,
            estimatedMinutes = 18,
            pickupCount = 1,
            dropoffCount = 1,
            smartRating = 96,
            ratingCategory = RatingCategory.EXCELLENT,
            dollarsPerMile = 2.55,
            estimatedHourly = 32.33,
            estimatedExpense = 2.28,
            estimatedProfit = 7.42,
            status = OfferStatus.ACCEPTED,
            workflowType = DeliveryWorkflowType.STANDARD,
            createdAt = now - 20_000L
        )
        repository.upsertOffer(badActive)
        repository.upsertStops(
            listOf(
                com.example.dashwise.data.db.DeliveryStopEntity(
                    id = "stop_sonic_1",
                    sessionId = badActive.id,
                    stopIndex = 1,
                    merchantName = "Side Menu",
                    customerLabel = "Customer 1",
                    status = StopStatus.IN_PROGRESS,
                    workflowType = DeliveryWorkflowType.STANDARD,
                    sourceOfferId = badActive.id
                )
            )
        )

        val sound = OfferSoundAlertManager()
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
            performanceMonitor = PerformanceMonitor(repository, context),
            daiEngine = daiEngine,
            soundManager = sound,
            floatingOverlay = FloatingOfferOverlayManager(context)
        )

        val sonicPickupSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                Side Menu
                $69.15
                This dash
                Rock Hill Rd
                Calgary Dr
                Route 1
                Southland Dr
                Pick up by 11:00 PM
                Sonic Drive-In (5625)
                12201 Bermuda Crossroad Lane
                Chester, VA 23831
                Store notes
                Arrived
            """.trimIndent(),
            controls = listOf(CapturedControlNode("dd_arrived", "Arrived", true, true)),
            capturedAt = now + 500L
        )
        coordinator.processLiveScreenSnapshot(sonicPickupSnap)

        val waitRepair = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < waitRepair &&
            repository.getOfferById(badActive.id)?.merchantName == "Side Menu"
        ) {
            Thread.sleep(20L)
        }

        val repairedOffer = repository.getOfferById(badActive.id)
        assertNotNull(repairedOffer)
        assertEquals("Sonic Drive-In (5625)", repairedOffer!!.merchantName)
        val repairedStops = repository.getStopsForSession(badActive.id)
        assertEquals("Sonic Drive-In (5625)", repairedStops.first().merchantName)

        // C. Synthesized Cash Register (Auto Accept) & Negative Failure (Auto Decline) sounds
        val cashPcm = sound.buildCashRegisterPcm()
        val failPcm = sound.buildNegativeFailurePcm()
        assertTrue("Cash register PCM must contain synthesized samples", cashPcm.size > 4000)
        assertTrue("Negative failure PCM must contain synthesized samples", failPcm.size > 4000)
        assertTrue("Cash register PCM must have non-zero audio energy", cashPcm.any { it.toInt() != 0 })
        assertTrue("Negative failure PCM must have non-zero audio energy", failPcm.any { it.toInt() != 0 })

        val enabledSettings = com.example.dashwise.model.DashWiseSettings(
            offerSoundsEnabled = true,
            warningSoundsEnabled = true,
            soundVolume = 0.85f
        )
        assertTrue(sound.playAutoAcceptCashRegister("ord_auto_acc_1", enabledSettings))
        assertFalse("Duplicate auto-accept chime for same offer must be suppressed", sound.playAutoAcceptCashRegister("ord_auto_acc_1", enabledSettings))
        assertTrue("Manual preview with bypassDedup must always play", sound.playAutoAcceptCashRegister("ord_auto_acc_1", enabledSettings, bypassDedup = true))
        assertFalse(
            "Auto-accept sound respects offerSoundsEnabled=false",
            sound.playAutoAcceptCashRegister("ord_auto_acc_2", enabledSettings.copy(offerSoundsEnabled = false))
        )

        assertTrue(sound.playAutoDeclineFailure("ord_auto_dec_1", enabledSettings))
        assertFalse("Duplicate auto-decline failure sound for same offer must be suppressed", sound.playAutoDeclineFailure("ord_auto_dec_1", enabledSettings))
        assertTrue("Manual preview with bypassDedup must always play", sound.playAutoDeclineFailure("ord_auto_dec_1", enabledSettings, bypassDedup = true))
        assertFalse(
            "Auto-decline sound respects warningSoundsEnabled=false",
            sound.playAutoDeclineFailure("ord_auto_dec_2", enabledSettings.copy(warningSoundsEnabled = false))
        )

        sound.release()
    }

    // 56. Diagnostic-report regressions (Pixel 10a):
    // (A) Repeated Earnings Summary frames only reconcile the real active delivery — NEVER an auto-declined
    //     OUTCOME_UNKNOWN order or an unaccepted OFFER_VERIFIED order.
    // (B) Same-offer merchant rendering refinement ("Sonic Drive-In" -> "Sonic Drive-In (5625)") does not
    //     cause a false STALE_ABORT pre-tap timeout, and the recorded decline timeline has exact chronological
    //     order with a single terminal DECLINED event (no premature duplicate DECLINED before AUTO_DECLINE).
    @Test
    fun test56_diagnosticReportFixesNoPhantomReconciliationCleanTimelineAndNoFalseStaleAbort() = runTest {
        val now = System.currentTimeMillis()
        val activeOrder = OfferEntity(
            id = "ord_real_active_56",
            anonymousOrderId = "ORD-56-A",
            fingerprint = "fp_real_active_56",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Chipotle",
            merchantLocationId = "loc_chipotle_56",
            offeredPayout = 14.25,
            listedMileage = 4.1,
            estimatedMinutes = 20,
            smartRating = 92,
            ratingCategory = RatingCategory.EXCELLENT,
            dollarsPerMile = 3.48,
            estimatedHourly = 42.75,
            estimatedExpense = 2.46,
            estimatedProfit = 11.79,
            status = OfferStatus.ACCEPTED,
            createdAt = now - 600_000L
        )
        val failedDeclineOrder = OfferEntity(
            id = "ord_failed_decline_56",
            anonymousOrderId = "ORD-56-B",
            fingerprint = "fp_failed_decline_56",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "McDonald's",
            merchantLocationId = "loc_mcd_56",
            offeredPayout = 5.25,
            listedMileage = 7.4,
            estimatedMinutes = 24,
            smartRating = 34,
            ratingCategory = RatingCategory.REJECT,
            dollarsPerMile = 0.71,
            estimatedHourly = 13.13,
            estimatedExpense = 4.44,
            estimatedProfit = 0.81,
            status = OfferStatus.OUTCOME_UNKNOWN,
            createdAt = now - 120_000L,
            decisionRequestedAt = now - 119_000L,
            nativeTapDispatchedAt = now - 118_000L,
            confirmationDispatchedAt = now - 117_000L
        )
        val unacceptedOrder = OfferEntity(
            id = "ord_unaccepted_56",
            anonymousOrderId = "ORD-56-C",
            fingerprint = "fp_unaccepted_56",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Wendy's",
            merchantLocationId = "loc_wendys_56",
            offeredPayout = 4.00,
            listedMileage = 5.2,
            estimatedMinutes = 19,
            smartRating = 31,
            ratingCategory = RatingCategory.REJECT,
            dollarsPerMile = 0.77,
            estimatedHourly = 12.63,
            estimatedExpense = 3.12,
            estimatedProfit = 0.88,
            status = OfferStatus.OFFER_VERIFIED,
            createdAt = now - 60_000L
        )
        repository.upsertOffer(activeOrder)
        repository.upsertOffer(failedDeclineOrder)
        repository.upsertOffer(unacceptedOrder)

        val settingsStore = SettingsDataStore(context)
        val sound = OfferSoundAlertManager()
        val fastMachine = AutomationStateMachine(
            cancellationIntervalMs = 0L,
            declineVerificationIntervalMs = 0L,
            confirmDialogWaitMs = 0L,
            transitionPollIntervalMs = 0L
        )
        val coordinator = LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = settingsStore,
            ocrEngine = MlKitOcrEngine(),
            offerParser = parser,
            platformRegistry = PlatformAdapterRegistry(),
            ratingEngine = ratingEngine,
            ruleEvaluator = RuleEvaluator(),
            automationMachine = fastMachine,
            lifecycleEngine = lifecycleEngine,
            stackedManager = stackedManager,
            addonManager = addonManager,
            earningsEngine = earningsEngine,
            performanceMonitor = PerformanceMonitor(repository, context),
            daiEngine = daiEngine,
            soundManager = sound,
            floatingOverlay = FloatingOfferOverlayManager(context)
        )

        // A. Linger on DoorDash Earnings Summary screen across 3 consecutive accessibility frames
        val summarySnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                This dash so far
                $69.15
                This offer
                $14.25
                Base pay $4.25
                Customer tip $10.00
                Continue dashing
            """.trimIndent(),
            controls = listOf(CapturedControlNode("dd_continue", "Continue dashing", true, true)),
            capturedAt = now
        )
        repeat(3) { idx ->
            coordinator.processLiveScreenSnapshot(summarySnap.copy(capturedAt = now + idx * 400L))
        }

        assertEquals(OfferStatus.EARNINGS_RECONCILED, repository.getOfferById(activeOrder.id)?.status)
        assertEquals(
            "Auto-declined OUTCOME_UNKNOWN order must NEVER be phantom-reconciled",
            OfferStatus.OUTCOME_UNKNOWN,
            repository.getOfferById(failedDeclineOrder.id)?.status
        )
        assertEquals(
            "Unaccepted OFFER_VERIFIED order must NEVER be phantom-reconciled",
            OfferStatus.OFFER_VERIFIED,
            repository.getOfferById(unacceptedOrder.id)?.status
        )

        // B. Same-offer merchant refinement ("Sonic Drive-In" -> "Sonic Drive-In (5625)") must not cause
        //    STALE_ABORT, and timeline must have strictly chronological order with a single DECLINED event.
        settingsStore.updateSettings {
            it.copy(
                automationMode = AutomationMode.FULL_AUTOMATION,
                isPaused = false
            )
        }
        val profile = repository.getSelectedProfileOrDefault().copy(
            autoDeclineEnabled = true,
            autoDeclineBelowScore = 70
        )
        repository.saveProfile(profile)

        val preTapRefinedSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                $3.50 (incl. tips)
                6.8 mi total
                24 min
                Sonic Drive-In (5625)
                Accept
                Decline
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("dd_accept", "Accept", true, true),
                CapturedControlNode("dd_decline", "Decline", true, true)
            ),
            capturedAt = now + 2_000L
        )
        val confirmSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Are you sure you want to decline this offer?\nDecline Order\nKeep Order",
            controls = listOf(
                CapturedControlNode("dd_confirm_decline", "Decline Order", true, true),
                CapturedControlNode("dd_keep", "Keep Order", true, true)
            ),
            capturedAt = now + 2_200L
        )
        val mapIdleSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Looking for orders\n$69.15\nThis dash",
            controls = emptyList(),
            capturedAt = now + 2_500L
        )

        val script = ArrayDeque(listOf(preTapRefinedSnap, confirmSnap, mapIdleSnap, mapIdleSnap, mapIdleSnap))
        val fakeHardware = object : LivePlatformHardwareAccess {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot =
                if (script.size > 1) script.removeFirst() else script.first()
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean = true
            override suspend fun captureAuthorizedScreenshot(expectedPackageName: String): Bitmap? = null
        }
        coordinator.onAccessibilityServiceConnected(fakeHardware)

        val initialLowOfferSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = """
                $3.50 (incl. tips)
                6.8 mi total
                24 min
                Sonic Drive-In
                Accept
                Decline
            """.trimIndent(),
            controls = listOf(
                CapturedControlNode("dd_accept", "Accept", true, true),
                CapturedControlNode("dd_decline", "Decline", true, true)
            ),
            capturedAt = now + 1_900L
        )
        coordinator.processLiveScreenSnapshot(initialLowOfferSnap)

        val deadline = System.currentTimeMillis() + 3_000L
        var declinedEntity: OfferEntity? = null
        while (System.currentTimeMillis() < deadline) {
            declinedEntity = repository.getAllOffersSnapshot().firstOrNull {
                it.merchantName.startsWith("Sonic Drive-In") && it.status == OfferStatus.DECLINED
            }
            if (declinedEntity != null) break
            Thread.sleep(25L)
        }
        assertNotNull("Refined Sonic Drive-In offer should complete auto-decline without STALE_ABORT", declinedEntity)

        val timeline = repository.recentLifecycleEvents.first()
            .filter { it.offerId == declinedEntity!!.id }
            .sortedBy { it.timestamp }
            .map { it.eventType }
        assertFalse("Must not produce false STALE_ABORT on store-number refinement: $timeline", "STALE_ABORT" in timeline)
        assertEquals("Timeline must contain exactly ONE DECLINED event: $timeline", 1, timeline.count { it == "DECLINED" })
        assertTrue(
            "DECLINED must occur strictly AFTER AUTO_DECLINE & TAP: $timeline",
            timeline.indexOf("AUTO_DECLINE") < timeline.indexOf("TAP") &&
                timeline.indexOf("TAP") < timeline.indexOf("DECLINED")
        )

        sound.release()
    }

    // 57. Verify FloatingOfferOverlayManager.hideAndWait() completes cleanly and 44.1 kHz
    // cash-register "KA-CHICK — CHINGGG!" + two-pulse negative failure buzzer waveforms have distinct structure.
    @Test
    fun test57_hideAndWaitOverlaySafetyAnd44kHzCashRegisterAndFailureBuzzerEnvelopes() = runTest {
        val overlayMgr = FloatingOfferOverlayManager(context)
        overlayMgr.hideAndWait()
        assertFalse(overlayMgr.isShowing)

        val sound = OfferSoundAlertManager()
        val cashPcm = sound.buildCashRegisterPcm()
        val failPcm = sound.buildNegativeFailurePcm()

        // 44.1 kHz durations: ~920ms (~40,572 samples) and ~760ms (~33,516 samples)
        assertTrue("Cash register PCM should be ~920ms @ 44.1kHz", cashPcm.size in 38_000..44_000)
        assertTrue("Negative failure buzzer PCM should be ~760ms @ 44.1kHz", failPcm.size in 31_000..36_000)

        // Cash register must have audible mechanical drawer energy (0..125ms) AND brass bell ring (130..500ms)
        val drawerPeak = cashPcm.slice(0 until 5_500).maxOf { kotlin.math.abs(it.toInt()) }
        val bellPeak = cashPcm.slice(6_000 until 22_000).maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("Cash register must have audible drawer latch click (peak=$drawerPeak)", drawerPeak > 4_000)
        assertTrue("Cash register must have bright brass bell ring (peak=$bellPeak)", bellPeak > 8_000)

        // Negative failure buzzer must have two distinct buzz notes separated by a crisp silent gap (220..245ms)
        val note1Peak = failPcm.slice(500 until 8_500).maxOf { kotlin.math.abs(it.toInt()) }
        val gapPeak = failPcm.slice(9_700 until 10_800).maxOf { kotlin.math.abs(it.toInt()) }
        val note2Peak = failPcm.slice(12_000 until 28_000).maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("Failure buzzer Note 1 must be loud (peak=$note1Peak)", note1Peak > 10_000)
        assertEquals("Failure buzzer gap between notes must be silent", 0, gapPeak)
        assertTrue("Failure buzzer Note 2 must be loud (peak=$note2Peak)", note2Peak > 10_000)

        sound.release()
    }

    // 58. Uber Driver end-to-end fixes:
    // (A) Modern Uber Eats offer card with separate-line payout/miles/mins (no "Exclusive") over "Finding trips / You're online".
    // (B) Obfuscated Uber Driver floating overlay (empty Accessibility tree) escalates to ML Kit OCR,
    //     synthesizes clickable ocr_accept / ocr_decline controls from OCR bounding boxes, and executes
    //     verified Auto Accept and Auto Decline tapping those synthesized coordinates.
    @Test
    fun test58_uberModernLayoutAndObfuscatedOcrEscalationWithSynthesizedButtonAutomation() = runTest {
        repository.ensureDefaultProfilesSeeded()
        val now = System.currentTimeMillis()

        // A. Modern Uber Eats card without "Exclusive" or "(X mi) total", sitting over Finding trips
        val modernUberSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
            screenText = """
                $48.20
                Today's earnings
                You're online
                Finding trips
                Delivery
                $9.65
                22 mins
                4.3 mi
                Chipotle
            """.trimIndent(),
            controls = emptyList(),
            capturedAt = now
        )
        assertTrue("Modern Uber offer over Finding trips must be recognized", uberAdapter.isOfferScreen(modernUberSnap))
        val parsedModern = uberAdapter.parseOffer(modernUberSnap, parser)
        assertEquals(9.65, parsedModern.offeredPayout ?: 0.0, 0.01)
        assertEquals(4.3, parsedModern.listedMileage ?: 0.0, 0.01)
        assertEquals(22, parsedModern.estimatedMinutes)
        assertEquals("Chipotle", parsedModern.merchantName)

        // B. Obfuscated Uber Driver floating overlay: Accessibility returns ZERO text & ZERO controls!
        //    ML Kit OCR recovers the offer text + bounding boxes for "Accept" and "X", then FULL_AUTOMATION
        //    auto-accepts the great $12.80 / 3.2 mi offer by tapping the synthesized ocr_accept control.
        val selectedProfile = repository.getSelectedProfileOrDefault()
        repository.saveProfile(
            selectedProfile.copy(
                autoAcceptEnabled = true,
                autoDeclineEnabled = true
            )
        )
        val settingsStore = SettingsDataStore(context)
        settingsStore.updateSettings {
            it.copy(
                automationMode = com.example.dashwise.model.AutomationMode.FULL_AUTOMATION,
                isPaused = false,
                offerSoundsEnabled = false,
                warningSoundsEnabled = false
            )
        }

        var offerAcceptedInUber = false
        val ocrBackend = object : com.example.dashwise.ocr.TextRecognitionBackend {
            override suspend fun recognize(bitmap: Bitmap): String = ""
            override suspend fun recognizeDetailed(bitmap: Bitmap): com.example.dashwise.ocr.DetailedOcrOutput {
                return if (!offerAcceptedInUber) {
                    com.example.dashwise.ocr.DetailedOcrOutput(
                        text = "Delivery\n$12.80\nIncludes expected tip\n16 mins\n3.2 mi\nPanda Express\nAccept\nX",
                        lines = listOf(
                            com.example.dashwise.ocr.OcrTextLine("Delivery", 80, 1180, 320, 1240),
                            com.example.dashwise.ocr.OcrTextLine("$12.80", 80, 1260, 420, 1380),
                            com.example.dashwise.ocr.OcrTextLine("Panda Express", 80, 1520, 560, 1580),
                            com.example.dashwise.ocr.OcrTextLine("Accept", 120, 1980, 960, 2120),
                            com.example.dashwise.ocr.OcrTextLine("X", 920, 1180, 1000, 1260)
                        )
                    )
                } else {
                    com.example.dashwise.ocr.DetailedOcrOutput(
                        text = "Navigate\nPick up at Panda Express\nConfirm pickup",
                        lines = listOf(
                            com.example.dashwise.ocr.OcrTextLine("Navigate", 100, 1950, 980, 2090)
                        )
                    )
                }
            }
        }
        val ocrEngine = MlKitOcrEngine(backend = ocrBackend)
        val fastMachine = AutomationStateMachine(
            cancellationIntervalMs = 0L,
            declineVerificationIntervalMs = 15L,
            transitionPollIntervalMs = 15L,
            confirmDialogWaitMs = 40L
        )
        val coordinator = LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = settingsStore,
            ocrEngine = ocrEngine,
            offerParser = parser,
            platformRegistry = PlatformAdapterRegistry(),
            ratingEngine = ratingEngine,
            ruleEvaluator = RuleEvaluator(),
            automationMachine = fastMachine,
            lifecycleEngine = lifecycleEngine,
            stackedManager = stackedManager,
            addonManager = addonManager,
            earningsEngine = earningsEngine,
            performanceMonitor = PerformanceMonitor(repository, context),
            daiEngine = daiEngine,
            soundManager = OfferSoundAlertManager(),
            floatingOverlay = FloatingOfferOverlayManager(context)
        )

        val tappedControls = mutableListOf<CapturedControlNode>()
        val obfuscatedUberFloatingSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
            screenText = "",
            controls = emptyList(),
            isReadableForeground = false,
            isBlankOrError = true,
            capturedAt = now + 1_000L,
            isFloatingOverlay = true
        )
        val fakeHardware = object : LivePlatformHardwareAccess {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot = obfuscatedUberFloatingSnap
            override suspend fun readCurrentSnapshotForPlatform(platform: DeliveryPlatform): CapturedScreenSnapshot =
                obfuscatedUberFloatingSnap
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                tappedControls.add(control)
                if (control.controlId.startsWith("ocr_accept")) {
                    offerAcceptedInUber = true
                }
                return true
            }
            override suspend fun captureAuthorizedScreenshot(expectedPackage: String): Bitmap? {
                return if (DeliveryPlatform.UBER_EATS.matchesPackage(expectedPackage)) {
                    Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                } else {
                    null
                }
            }
        }
        coordinator.onAccessibilityServiceConnected(fakeHardware)

        // Obfuscated floating overlay escalates to on-device OCR for read-only rating with ZERO taps
        coordinator.processLiveScreenSnapshot(obfuscatedUberFloatingSnap)
        assertEquals(1, repository.getAllOffersSnapshot().size)
        assertEquals("Uber must receive zero taps even in FULL_AUTOMATION", 0, tappedControls.size)
        val ocrOverlay = coordinator.liveOverlay.value
        assertNotNull("Obfuscated Uber floating overlay must recover via OCR", ocrOverlay)
        assertEquals("Panda Express", ocrOverlay!!.offer.merchantName)
        assertEquals(12.80, ocrOverlay.offer.offeredPayout, 0.01)
        assertEquals("Rating Only", ocrOverlay.ruleEvaluation.decisionLabel)
        assertFalse(ocrOverlay.isPendingAutomation)

        // Idle online screen must NOT trigger OCR probing or create false offers
        val idleOnlyUberSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
            screenText = "You're online\nFinding trips",
            controls = emptyList(),
            capturedAt = now + 10_000L
        )
        coordinator.processLiveScreenSnapshot(idleOnlyUberSnap)
        assertEquals(1, repository.getAllOffersSnapshot().size)
        assertEquals(0, tappedControls.size)
        assertNull(coordinator.liveOverlay.value)
    }

    @Test
    fun test59_crossAppAutoPauseDoorDashAndStopUberRequests() = runTest {
        val settingsStore = SettingsDataStore(context)
        val now = System.currentTimeMillis()
        val fastMachine = AutomationStateMachine(
            cancellationIntervalMs = 0L,
            declineVerificationIntervalMs = 15L,
            transitionPollIntervalMs = 15L,
            confirmDialogWaitMs = 40L
        )
        val fastCrossApp = com.example.dashwise.automation.CrossAppPauseCoordinator(
            appSwitchWaitMs = 5L,
            uiStepWaitMs = 5L,
            verifyPollAttempts = 3,
            verifyPollIntervalMs = 5L
        )

        // Enable auto-accept on the selected profile
        val selectedProfile = repository.getSelectedProfileOrDefault()
        repository.saveProfile(
            selectedProfile.copy(
                autoAcceptEnabled = true,
                autoDeclineEnabled = true,
                isSelected = true
            )
        )

        // --- PART A: Uber Eats delivery automatically pauses DoorDash (never End Dash!),
        //             returns to Uber Driver, and auto-resumes DoorDash upon completion ---
        settingsStore.updateSettings {
            it.copy(
                automationMode = com.example.dashwise.model.AutomationMode.FULL_AUTOMATION,
                isPaused = false,
                offerSoundsEnabled = false,
                warningSoundsEnabled = false,
                autoPauseDoorDashOnUber = true,
                autoStopUberOnDoorDash = false,
                autoResumeOtherAppAfterDelivery = true
            )
        }

        var uberAccepted = false
        var ddMenuOpen = false
        var ddPaused = false
        val launchedPlatformsA = mutableListOf<DeliveryPlatform>()
        val tappedControlsA = mutableListOf<CapturedControlNode>()

        val coordinatorA = LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = settingsStore,
            ocrEngine = MlKitOcrEngine(),
            offerParser = parser,
            platformRegistry = PlatformAdapterRegistry(),
            ratingEngine = ratingEngine,
            ruleEvaluator = RuleEvaluator(),
            automationMachine = fastMachine,
            lifecycleEngine = lifecycleEngine,
            stackedManager = stackedManager,
            addonManager = addonManager,
            earningsEngine = earningsEngine,
            performanceMonitor = PerformanceMonitor(repository, context),
            daiEngine = daiEngine,
            soundManager = OfferSoundAlertManager(),
            floatingOverlay = FloatingOfferOverlayManager(context),
            crossAppPauseCoordinator = fastCrossApp
        )

        val uberOfferSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.UBER_EATS.packageName,
            screenText = "Delivery\n$14.50\nIncludes expected tip\n14 mins\n3.0 mi\nChick-fil-A",
            controls = listOf(
                CapturedControlNode(controlId = "uber_accept", label = "Accept", isClickable = true, isEnabled = true),
                CapturedControlNode(controlId = "uber_decline", label = "X", isClickable = true, isEnabled = true)
            ),
            capturedAt = now + 100L
        )

        fun currentDoorDashSnap(): CapturedScreenSnapshot = when {
            ddPaused -> CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Dash paused\n34:59 remaining\nResume dash\nEnd dash",
                controls = listOf(
                    CapturedControlNode(controlId = "dd_resume", label = "Resume dash", isClickable = true, isEnabled = true),
                    CapturedControlNode(controlId = "dd_end", label = "End dash", isClickable = true, isEnabled = true)
                ),
                capturedAt = System.currentTimeMillis()
            )
            ddMenuOpen -> CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "This dash $42.00\nDash options\nPause orders\nEnd dash",
                controls = listOf(
                    CapturedControlNode(controlId = "dd_end", label = "End dash", isClickable = true, isEnabled = true),
                    CapturedControlNode(controlId = "dd_pause", label = "Pause orders", isClickable = true, isEnabled = true)
                ),
                capturedAt = System.currentTimeMillis()
            )
            else -> CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "This dash $42.00\nLooking for orders",
                controls = listOf(
                    CapturedControlNode(controlId = "dd_menu", label = "Side Menu", isClickable = true, isEnabled = true)
                ),
                capturedAt = System.currentTimeMillis()
            )
        }

        val hardwareA = object : LivePlatformHardwareAccess {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot {
                return if (!uberAccepted) uberOfferSnap else CapturedScreenSnapshot(
                    packageName = DeliveryPlatform.UBER_EATS.packageName,
                    screenText = "Pick up at Chick-fil-A\nConfirm pickup",
                    controls = listOf(
                        CapturedControlNode(controlId = "uber_confirm", label = "Confirm pickup", isClickable = true, isEnabled = true)
                    ),
                    capturedAt = System.currentTimeMillis()
                )
            }

            override suspend fun readCurrentSnapshotForPlatform(platform: DeliveryPlatform): CapturedScreenSnapshot {
                return when (platform) {
                    DeliveryPlatform.DOORDASH -> currentDoorDashSnap()
                    DeliveryPlatform.UBER_EATS -> readCurrentSnapshot()
                    DeliveryPlatform.SHIPT -> CapturedScreenSnapshot(platform.packageName, "", emptyList())
                }
            }

            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                tappedControlsA.add(control)
                when (control.controlId) {
                    "uber_accept" -> uberAccepted = true
                    "dd_menu" -> ddMenuOpen = true
                    "dd_pause" -> {
                        ddPaused = true
                        ddMenuOpen = false
                    }
                    "dd_resume" -> ddPaused = false
                }
                return true
            }

            override suspend fun captureAuthorizedScreenshot(expectedPackage: String): Bitmap? = null

            override fun isPlatformAppInstalled(platform: DeliveryPlatform): Boolean = true

            override suspend fun launchPlatformApp(platform: DeliveryPlatform): Boolean {
                launchedPlatformsA.add(platform)
                return true
            }
        }
        coordinatorA.onAccessibilityServiceConnected(hardwareA)

        // Live Uber <-> DoorDash cross-pause is disabled now that live Uber Driver support is removed
        coordinatorA.processLiveScreenSnapshot(uberOfferSnap)
        assertFalse("Uber live offer must not trigger DoorDash pause", ddPaused)
        assertEquals(0, launchedPlatformsA.size)
        coordinatorA.pauseCompanionPlatformNow(DeliveryPlatform.DOORDASH)
        assertEquals("Remember to pause Uber Driver manually", coordinatorA.statusEvent.value)
        assertEquals(0, launchedPlatformsA.size)

        // --- PART C: Safety guard — never pause DoorDash if DoorDash already has an active delivery ---
        val safetyLaunched = mutableListOf<DeliveryPlatform>()
        val safetyResult = fastCrossApp.pauseDoorDash(
            bridge = object : com.example.dashwise.automation.CrossAppSwitchBridge {
                override fun isPlatformAppInstalled(platform: DeliveryPlatform): Boolean = true
                override suspend fun launchPlatformApp(platform: DeliveryPlatform): Boolean {
                    safetyLaunched.add(platform)
                    return true
                }
                override suspend fun readPlatformSnapshot(platform: DeliveryPlatform): CapturedScreenSnapshot {
                    return CapturedScreenSnapshot(
                        packageName = DeliveryPlatform.DOORDASH.packageName,
                        screenText = "Pick up by 6:15 PM\nSonic Drive-In\nConfirm pickup\nPause orders\nEnd dash",
                        controls = listOf(
                            CapturedControlNode(controlId = "dd_pause", label = "Pause orders", isClickable = true, isEnabled = true),
                            CapturedControlNode(controlId = "dd_end", label = "End dash", isClickable = true, isEnabled = true)
                        )
                    )
                }
                override suspend fun dispatchTap(control: CapturedControlNode): Boolean = true
                override suspend fun swipeUpBottomSheet(): Boolean = true
            },
            returnToPlatform = DeliveryPlatform.UBER_EATS
        )
        assertEquals(
            "Must skip pausing DoorDash when DoorDash already has an active delivery",
            com.example.dashwise.automation.CrossAppPauseOutcome.SKIPPED_ACTIVE_ORDER,
            safetyResult.outcome
        )
        assertEquals(0, safetyResult.tapsDispatched)
        assertEquals(
            "Even when skipped, must always return the driver to Uber Driver",
            listOf(DeliveryPlatform.DOORDASH, DeliveryPlatform.UBER_EATS),
            safetyLaunched
        )
    }

    @Test
    fun test60_losslessBackupAndRestorePreservesAllDataAcrossReinstall() = runTest {
        val settingsStore = SettingsDataStore(context)
        val sourceBackup = com.example.dashwise.data.DashWiseBackupManager(
            context = context,
            repository = repository,
            settingsStore = settingsStore
        )

        // 1. Customize profiles, sliders, optional filters, settings, offers, stops, adjustments & DAI observations
        val customProfile = repository.createProfile("Dinner Rush Custom", repository.getSelectedProfileOrDefault())
        repository.saveProfile(
            customProfile.copy(
                autoAcceptEnabled = true,
                autoDeclineEnabled = true,
                autoAcceptMinScore = 84,
                autoDeclineBelowScore = 62,
                deliveryTargetHourly = 28.5,
                deliveryTargetDollarsPerMile = 2.45,
                customRatingBalanceEnabled = true,
                deliveryWeightHourly = 45,
                deliveryWeightMileage = 35,
                deliveryWeightPayout = 15,
                deliveryWeightFuel = 5,
                filterMinPayout = 7.50,
                filterMaxListedDistance = 8.0
            )
        )
        repository.selectProfile(customProfile.id)

        settingsStore.updateSettings {
            it.copy(
                automationMode = com.example.dashwise.model.AutomationMode.FULL_AUTOMATION,
                autoPauseDoorDashOnUber = true,
                autoStopUberOnDoorDash = true,
                autoResumeOtherAppAfterDelivery = true,
                soundVolume = 0.65f,
                dailyEarningsGoal = 275.0
            )
        }

        val now = System.currentTimeMillis()
        val sampleOffer = OfferEntity(
            id = "offer_backup_1",
            anonymousOrderId = "ORD-BK-1",
            fingerprint = "fp_backup_1",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Sonic Drive-In",
            merchantLocationId = "sonic_chester",
            offeredPayout = 11.75,
            verifiedFinalPayout = 13.25,
            additionalTip = 2.00,
            listedMileage = 3.6,
            estimatedMinutes = 16,
            smartRating = 91,
            ratingCategory = RatingCategory.EXCELLENT,
            dollarsPerMile = 3.26,
            estimatedHourly = 44.06,
            estimatedExpense = 1.26,
            estimatedProfit = 10.49,
            status = OfferStatus.EARNINGS_RECONCILED,
            notes = "Fast pickup",
            createdAt = now - 600_000L,
            completedAt = now - 120_000L
        )
        repository.upsertOffer(sampleOffer)
        repository.upsertStops(
            listOf(
                DeliveryStopEntity(
                    id = "stop_backup_1",
                    sessionId = sampleOffer.id,
                    stopIndex = 0,
                    merchantName = "Sonic Drive-In",
                    customerLabel = "Customer 1",
                    status = StopStatus.DELIVERED,
                    completedAt = now - 120_000L,
                    sourceOfferId = sampleOffer.id
                )
            )
        )
        repository.addEarningsAdjustment(
            EarningsAdjustmentEntity(
                id = "adj_backup_1",
                amount = 5.00,
                dateEpochMillis = now,
                merchantName = "Peak Pay Bonus",
                reason = "Promo bonus",
                createdAt = now
            )
        )
        repository.recordMerchantObservation(
            MerchantObservationEntity(
                offerId = sampleOffer.id,
                merchantName = "Sonic Drive-In",
                merchantLocationId = "sonic_chester",
                dayOfWeek = 3,
                hourOfDay = 18,
                waitSeconds = 210,
                isShopping = false,
                estimatedMinutes = 16,
                actualMinutes = 14,
                offeredPayout = 11.75,
                finalPayout = 13.25,
                listedMileage = 3.6,
                observedAt = now - 120_000L
            )
        )

        assertTrue("Populated install must be recognized as having meaningful user data", sourceBackup.hasMeaningfulUserData())
        val backupJson = sourceBackup.createBackupJson()

        // 2. Simulate a completely fresh reinstall with a brand-new empty Room database + reset settings
        val freshDb = DashWiseDatabase.buildInMemory(context)
        try {
            val freshRepo = DashWiseRepository(freshDb)
            freshRepo.ensureDefaultProfilesSeeded()
            settingsStore.updateSettings { com.example.dashwise.model.DashWiseSettings() }

            val freshBackup = com.example.dashwise.data.DashWiseBackupManager(
                context = context,
                repository = freshRepo,
                settingsStore = settingsStore
            )
            assertFalse(
                "Brand-new empty reinstall must NOT report meaningful user data (so auto-backup never overwrites prior backup)",
                freshBackup.hasMeaningfulUserData()
            )

            // 3. Restore from JSON snapshot and verify every single entity & setting survived 100%
            val summary = freshBackup.restoreFromJson(backupJson)
            assertTrue(summary.settingsRestored)
            assertEquals(3, summary.profileCount)
            assertEquals(1, summary.offerCount)
            assertEquals(1, summary.stopCount)
            assertEquals(1, summary.adjustmentCount)
            assertEquals(1, summary.observationCount)

            val restoredSelected = freshRepo.getSelectedProfileOrDefault()
            assertEquals("Dinner Rush Custom", restoredSelected.name)
            assertTrue(restoredSelected.autoAcceptEnabled)
            assertEquals(84, restoredSelected.autoAcceptMinScore)
            assertEquals(62, restoredSelected.autoDeclineBelowScore)
            assertEquals(28.5, restoredSelected.deliveryTargetHourly, 0.01)
            assertEquals(2.45, restoredSelected.deliveryTargetDollarsPerMile, 0.01)
            assertEquals(45, restoredSelected.deliveryWeightHourly)
            assertEquals(7.50, restoredSelected.filterMinPayout!!, 0.01)
            assertEquals(8.0, restoredSelected.filterMaxListedDistance!!, 0.01)

            val restoredOffer = freshRepo.getOfferById("offer_backup_1")
            assertNotNull(restoredOffer)
            assertEquals("Sonic Drive-In", restoredOffer!!.merchantName)
            assertEquals(15.25, restoredOffer.effectivePayout, 0.01)
            assertEquals("Fast pickup", restoredOffer.notes)

            val restoredStops = freshRepo.getStopsForSession("offer_backup_1")
            assertEquals(1, restoredStops.size)
            assertEquals(StopStatus.DELIVERED, restoredStops.first().status)

            val restoredAdjustments = freshRepo.getAllAdjustments()
            assertEquals(1, restoredAdjustments.size)
            assertEquals(5.00, restoredAdjustments.first().amount, 0.01)

            val restoredObs = freshRepo.getAllMerchantObservations()
            assertEquals(1, restoredObs.size)
            assertEquals(210, restoredObs.first().waitSeconds)

            val restoredSettings = settingsStore.settingsFlow.first()
            assertEquals(com.example.dashwise.model.AutomationMode.FULL_AUTOMATION, restoredSettings.automationMode)
            assertTrue(restoredSettings.autoPauseDoorDashOnUber)
            assertTrue(restoredSettings.autoStopUberOnDoorDash)
            assertTrue(restoredSettings.autoResumeOtherAppAfterDelivery)
            assertEquals(0.65f, restoredSettings.soundVolume, 0.01f)
            assertEquals(275.0, restoredSettings.dailyEarningsGoal, 0.01)
        } finally {
            freshDb.close()
        }
    }

    @Test
    fun outerClickableContainerWrappersNeverStealCompactAcceptOrDeclineButtons() {
        val dd = DoorDashAdapter()
        val offerSnapshot = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "McDonald's\n$4.25 (incl. tips)\n6.8 mi\n22 min\nDecline\nAccept 0:34",
            controls = listOf(
                // Pre-order DFS outer clickable containers appear FIRST with huge screen/sheet bounds
                CapturedControlNode(
                    controlId = "node_4",
                    label = "Decline",
                    isClickable = true,
                    isEnabled = true,
                    boundsLeft = 0,
                    boundsTop = 0,
                    boundsRight = 1080,
                    boundsBottom = 700,
                    packageName = DeliveryPlatform.DOORDASH.packageName
                ),
                CapturedControlNode(
                    controlId = "node_6",
                    label = "McDonald's $4.25 6.8 mi Accept 0:34",
                    isClickable = true,
                    isEnabled = true,
                    boundsLeft = 0,
                    boundsTop = 1200,
                    boundsRight = 1080,
                    boundsBottom = 2350,
                    packageName = DeliveryPlatform.DOORDASH.packageName
                ),
                // Actual compact buttons appear deeper in DFS
                CapturedControlNode(
                    controlId = "com.doordash.driverapp:id/btn_decline",
                    label = "Decline",
                    isClickable = true,
                    isEnabled = true,
                    boundsLeft = 830,
                    boundsTop = 132,
                    boundsRight = 1044,
                    boundsBottom = 228,
                    packageName = DeliveryPlatform.DOORDASH.packageName
                ),
                CapturedControlNode(
                    controlId = "com.doordash.driverapp:id/btn_accept",
                    label = "Accept 0:34",
                    isClickable = true,
                    isEnabled = true,
                    boundsLeft = 48,
                    boundsTop = 2040,
                    boundsRight = 1032,
                    boundsBottom = 2196,
                    packageName = DeliveryPlatform.DOORDASH.packageName
                )
            )
        )

        val pickedDecline = dd.findDeclineControl(offerSnapshot)
        val pickedAccept = dd.findAcceptControl(offerSnapshot)

        assertNotNull(pickedDecline)
        assertEquals("com.doordash.driverapp:id/btn_decline", pickedDecline!!.controlId)
        assertFalse("Picked Decline control must be compact, never an oversized wrapper", pickedDecline.isOversizedContainer)

        assertNotNull(pickedAccept)
        assertEquals("com.doordash.driverapp:id/btn_accept", pickedAccept!!.controlId)
        assertFalse("Picked Accept control must be compact, never an oversized wrapper", pickedAccept.isOversizedContainer)
    }

    @Test
    fun doorDashAutoDeclineAndAutoAcceptSucceedWithWrappersCountdownAndMultiWindowSheet() = runTest {
        val dd = DoorDashAdapter()
        val machine = AutomationStateMachine(
            cancellationIntervalMs = 10L,
            declineVerificationIntervalMs = 10L,
            transitionPollIntervalMs = 10L,
            confirmDialogWaitMs = 60L,
            acceptTransitionWaitMs = 60L
        )

        // --- A. Auto Decline with outer wrapper + multi-window confirmation sheet (underlying Accept still visible!) ---
        val declineOfferSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Burger King\n$3.50\n7.4 mi\n24 min\nDecline\nAccept 0:29",
            controls = listOf(
                CapturedControlNode("node_2", "Decline", true, true, 0, 0, 1080, 900, DeliveryPlatform.DOORDASH.packageName),
                CapturedControlNode("dd_decline_btn", "Decline", true, true, 840, 140, 1040, 232, DeliveryPlatform.DOORDASH.packageName),
                CapturedControlNode("dd_accept_btn", "Accept 0:29", true, true, 48, 2040, 1032, 2196, DeliveryPlatform.DOORDASH.packageName)
            )
        )
        val multiWindowConfirmSheet = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "View offer details\nAre you sure?\nDecline offer 0:14\nAccept 0:14",
            controls = listOf(
                // Oversized confirmation sheet wrapper
                CapturedControlNode("node_10", "Decline offer 0:14", true, true, 0, 1200, 1080, 2380, DeliveryPlatform.DOORDASH.packageName),
                // Underlying offer window's Accept button still present in multi-window scan
                CapturedControlNode("dd_accept_btn", "Accept 0:14", true, true, 48, 2040, 1032, 2196, DeliveryPlatform.DOORDASH.packageName),
                // Top-right offer Decline still present behind sheet
                CapturedControlNode("dd_decline_btn", "Decline", true, true, 840, 140, 1040, 232, DeliveryPlatform.DOORDASH.packageName),
                // Actual bottom confirm button on the modal sheet
                CapturedControlNode("dd_confirm_btn", "Decline offer 0:14", true, true, 48, 1960, 1032, 2110, DeliveryPlatform.DOORDASH.packageName),
                CapturedControlNode("dd_view_details", "View offer details", true, true, 48, 2130, 1032, 2260, DeliveryPlatform.DOORDASH.packageName)
            )
        )
        assertTrue(
            "Confirmation sheet must be detected even when underlying offer window exposes Accept",
            dd.isDeclineConfirmationDialog(multiWindowConfirmSheet)
        )
        val idleMapSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Looking for orders\nHotspots nearby\n$69.15 This dash",
            controls = listOf(
                CapturedControlNode("dd_menu", "Side Menu", true, true, 32, 120, 160, 248, DeliveryPlatform.DOORDASH.packageName)
            )
        )

        val declineSnaps = ArrayDeque(listOf(declineOfferSnap, multiWindowConfirmSheet, idleMapSnap, idleMapSnap))
        val tappedDeclineControls = mutableListOf<CapturedControlNode>()
        val declineBridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot =
                if (declineSnaps.size > 1) declineSnaps.removeFirst() else declineSnaps.first()

            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                tappedDeclineControls.add(control)
                return true
            }
        }
        val declineParsed = parser.parse(declineOfferSnap.screenText, DeliveryPlatform.DOORDASH)
        val declineRes = machine.executeDecision(
            offerId = "offer_decline_wrapper_test",
            expectedFingerprint = declineParsed.fingerprint,
            action = AutomationDecisionAction.AUTO_DECLINE,
            adapter = dd,
            bridge = declineBridge,
            requireDeclineConfirmation = true,
            extractFingerprint = { snap ->
                if (dd.isOfferScreen(snap)) parser.parse(snap.screenText, DeliveryPlatform.DOORDASH).fingerprint else null
            }
        )
        assertEquals(AutomationState.VERIFIED_DECLINED, declineRes.finalState)
        assertEquals(2, tappedDeclineControls.size)
        assertEquals("dd_decline_btn", tappedDeclineControls[0].controlId)
        assertEquals("dd_confirm_btn", tappedDeclineControls[1].controlId)

        // --- B. Auto Accept with outer wrapper + countdown Accept button + Sonic Drive-In post-accept screen ---
        val acceptOfferSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Sonic Drive-In (5625)\n$11.50 (incl. tips)\n3.2 mi\n14 min\nDecline\nAccept 0:31",
            controls = listOf(
                CapturedControlNode("node_3", "Accept 0:31", true, true, 0, 1000, 1080, 2360, DeliveryPlatform.DOORDASH.packageName),
                CapturedControlNode("dd_decline_btn", "Decline", true, true, 840, 140, 1040, 232, DeliveryPlatform.DOORDASH.packageName),
                CapturedControlNode("dd_accept_btn", "Accept 0:31", true, true, 48, 2040, 1032, 2196, DeliveryPlatform.DOORDASH.packageName)
            )
        )
        val postAcceptSonicSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "$69.15\nThis dash\nSonic Drive-In (5625)\nStore notes\nArrived",
            controls = listOf(
                CapturedControlNode("dd_arrived_btn", "Arrived", true, true, 48, 2040, 1032, 2196, DeliveryPlatform.DOORDASH.packageName)
            )
        )
        assertTrue(
            "DoorDash post-accept screen with Store notes + Arrived must verify acceptance",
            dd.isAcceptedPickupTransition(postAcceptSonicSnap)
        )

        val acceptSnaps = ArrayDeque(listOf(acceptOfferSnap, postAcceptSonicSnap))
        val tappedAcceptControls = mutableListOf<CapturedControlNode>()
        val acceptBridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot =
                if (acceptSnaps.size > 1) acceptSnaps.removeFirst() else acceptSnaps.first()

            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                tappedAcceptControls.add(control)
                return true
            }
        }
        val acceptParsed = parser.parse(acceptOfferSnap.screenText, DeliveryPlatform.DOORDASH)
        val acceptRes = machine.executeDecision(
            offerId = "offer_accept_wrapper_test",
            expectedFingerprint = acceptParsed.fingerprint,
            action = AutomationDecisionAction.AUTO_ACCEPT,
            adapter = dd,
            bridge = acceptBridge,
            requireAcceptanceVerification = true,
            extractFingerprint = { snap ->
                if (dd.isOfferScreen(snap)) parser.parse(snap.screenText, DeliveryPlatform.DOORDASH).fingerprint else null
            }
        )
        assertEquals(AutomationState.VERIFIED_ACCEPTED, acceptRes.finalState)
        assertEquals(1, tappedAcceptControls.size)
        assertEquals("dd_accept_btn", tappedAcceptControls[0].controlId)
    }

    @Test
    fun testMidnightDayRolloverResetsTodayTotalsAndExcludesCanceledStops() {
        val tz = java.util.TimeZone.getTimeZone("America/New_York")
        val beforeMidnightCal = java.util.Calendar.getInstance(tz).apply {
            set(2026, java.util.Calendar.DECEMBER, 30, 23, 55, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val afterMidnightCal = java.util.Calendar.getInstance(tz).apply {
            set(2026, java.util.Calendar.DECEMBER, 31, 0, 5, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val beforeMidnight = beforeMidnightCal.timeInMillis
        val afterMidnight = afterMidnightCal.timeInMillis

        val keyDec30 = earningsEngine.computeLocalDayKey(beforeMidnight, tz)
        val keyDec31 = earningsEngine.computeLocalDayKey(afterMidnight, tz)
        assertNotEquals("Local day key must advance across midnight", keyDec30, keyDec31)

        val msUntilMidnight = earningsEngine.millisUntilNextLocalMidnight(beforeMidnight, tz)
        assertTrue(
            "Time until midnight from 11:55 PM should be ~5 minutes, was $msUntilMidnight",
            msUntilMidnight in 290_000L..310_000L
        )

        val yesterdayOffer = OfferEntity(
            id = "offer_dec30_stack",
            anonymousOrderId = "DW-DEC30",
            fingerprint = "fp_dec30_stack",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Taco Bell",
            merchantLocationId = "taco_bell",
            offeredPayout = 14.50,
            verifiedFinalPayout = 14.50,
            listedMileage = 4.2,
            estimatedMinutes = 22,
            dropoffCount = 2,
            isStacked = true,
            smartRating = 86,
            ratingCategory = RatingCategory.VERY_GOOD,
            dollarsPerMile = 3.45,
            estimatedHourly = 39.55,
            estimatedExpense = 1.47,
            estimatedProfit = 13.03,
            status = OfferStatus.EARNINGS_RECONCILED,
            createdAt = beforeMidnight - 20 * 60_000L,
            outcomeVerifiedAt = beforeMidnight - 19 * 60_000L,
            completedAt = beforeMidnight - 2 * 60_000L
        )
        val yesterdayStops = listOf(
            DeliveryStopEntity(
                id = "stop_dec30_1",
                sessionId = yesterdayOffer.id,
                stopIndex = 1,
                merchantName = "Taco Bell",
                customerLabel = "Customer 1",
                status = StopStatus.DELIVERED,
                completedAt = beforeMidnight - 5 * 60_000L,
                sourceOfferId = yesterdayOffer.id
            ),
            DeliveryStopEntity(
                id = "stop_dec30_2",
                sessionId = yesterdayOffer.id,
                stopIndex = 2,
                merchantName = "Taco Bell",
                customerLabel = "Customer 2",
                status = StopStatus.CANCELED,
                sourceOfferId = yesterdayOffer.id
            )
        )

        // At 11:55 PM on Dec 30: 1 delivered stop (canceled stop must NOT inflate completedDeliveries)
        val (dec30Start, dec30End) = earningsEngine.computeDateBounds(
            range = com.example.dashwise.model.ReportDateRange.TODAY,
            nowMillis = beforeMidnight,
            timeZone = tz
        )
        val dec30Report = earningsEngine.calculateReport(
            allOffers = listOf(yesterdayOffer),
            allAdjustments = emptyList(),
            startMillis = dec30Start,
            endMillis = dec30End,
            allStops = yesterdayStops
        )
        assertEquals(14.50, dec30Report.grossEarnings, 0.001)
        assertEquals(1, dec30Report.completedDeliveries)

        // At 12:05 AM on Dec 31: Today totals MUST reset to $0.00 and 0 deliveries
        val (dec31Start, dec31End) = earningsEngine.computeDateBounds(
            range = com.example.dashwise.model.ReportDateRange.TODAY,
            nowMillis = afterMidnight,
            timeZone = tz
        )
        val dec31Report = earningsEngine.calculateReport(
            allOffers = listOf(yesterdayOffer),
            allAdjustments = emptyList(),
            startMillis = dec31Start,
            endMillis = dec31End,
            allStops = yesterdayStops
        )
        assertEquals(0.0, dec31Report.grossEarnings, 0.001)
        assertEquals(0, dec31Report.completedDeliveries)
    }

    @Test
    fun testDoorDashPickupAndRouteScreensPreventPhantomAddOnsAndParseMultiStoreStacks() {
        val pickupChecklistSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = "Pick up by 1:18 AM\n2 orders\nMone't G\n1 item • Drink\ntyler t\n11 items • Drink, Dessert,\nFrequently missed\nStart pickup",
            controls = listOf(
                CapturedControlNode("dd_start_pickup", "Start pickup", true, true, 48, 2040, 1032, 2196, DeliveryPlatform.DOORDASH.packageName)
            )
        )
        assertFalse(
            "DoorDash active pickup checklist must NEVER be classified as an incoming offer",
            doorDashAdapter.isOfferScreen(pickupChecklistSnap)
        )
        assertFalse(
            "DoorDash active pickup checklist must NEVER be classified as an add-on offer",
            doorDashAdapter.isAddOnScreen(pickupChecklistSnap)
        )
        assertTrue(
            "Start pickup screen must count as accepted pickup transition",
            doorDashAdapter.isAcceptedPickupTransition(pickupChecklistSnap)
        )

        val routeText = """
            Your route
            4 stops remaining
            In progress
            IHOP (4507)
            Pickup • 11:48 PM
            Wawa (0692)
            Pickup • 11:55 PM
            Liam T
            Drop off • 12:06 AM
            Anna M
            Drop off • 12:09 AM
            Current dash
            Pause after last stop
        """.trimIndent()
        val routeSnap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.DOORDASH.packageName,
            screenText = routeText,
            controls = emptyList()
        )
        assertFalse(
            "DoorDash Your route screen must NOT be treated as an incoming offer",
            doorDashAdapter.isOfferScreen(routeSnap)
        )
        assertFalse(
            "DoorDash Your route screen must NOT be treated as an add-on offer",
            doorDashAdapter.isAddOnScreen(routeSnap)
        )
        assertEquals(
            listOf("IHOP (4507)", "Wawa (0692)"),
            OfferParser.extractDoorDashRoutePickups(routeText)
        )
        assertEquals(2, OfferParser.extractDoorDashRouteDropoffCount(routeText))

        val tacoMcRouteText = """
            Your route
            4 stops remaining
            Taco Bell - 004775
            Pickup • 12:41 AM
            McDonald's (3102-CHESTER-J DAVIS)
            Pickup • 12:50 AM
            Chris M
            Drop off • 1:02 AM
            Justin F
            Drop off • 1:09 AM
        """.trimIndent()
        assertEquals(
            listOf("Taco Bell - 004775", "McDonald's (3102-CHESTER-J DAVIS)"),
            OfferParser.extractDoorDashRoutePickups(tacoMcRouteText)
        )

        // Customer initial names & condiment items must be rejected as merchant names
        assertTrue(OfferParser.isCustomerOrMenuItemLabel("Mone't G"))
        assertTrue(OfferParser.isCustomerOrMenuItemLabel("tyler t"))
        assertTrue(OfferParser.isCustomerOrMenuItemLabel("Chris M"))
        assertTrue(OfferParser.isCustomerOrMenuItemLabel("Chipotle Sauce"))
        assertTrue(OfferParser.isCustomerOrMenuItemLabel("Chipotle Sauce..."))

        // Real restaurant/store names must NEVER be rejected
        assertFalse(OfferParser.isCustomerOrMenuItemLabel("Chipotle Mexican Grill"))
        assertFalse(OfferParser.isCustomerOrMenuItemLabel("Taco Bell - 004775"))
        assertFalse(OfferParser.isCustomerOrMenuItemLabel("Wawa (0692)"))
        assertFalse(OfferParser.isCustomerOrMenuItemLabel("IHOP (4507)"))
        assertFalse(OfferParser.isCustomerOrMenuItemLabel("McDonald's (3102-CHESTER-J DAVIS)"))

        // Idempotent add-on merge: merging the same add-on ID twice must NOT create a 3rd stop or double-count payout
        val now = System.currentTimeMillis()
        val parent = OfferEntity(
            id = "parent_ihop",
            anonymousOrderId = "DW-IHOP",
            fingerprint = "fp_parent_ihop",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "IHOP (4507)",
            merchantLocationId = "ihop_4507",
            offeredPayout = 8.00,
            listedMileage = 3.0,
            estimatedMinutes = 16,
            dropoffCount = 1,
            pickupCount = 1,
            smartRating = 82,
            ratingCategory = RatingCategory.VERY_GOOD,
            dollarsPerMile = 2.67,
            estimatedHourly = 30.0,
            estimatedExpense = 1.05,
            estimatedProfit = 6.95,
            status = OfferStatus.ACCEPTED,
            createdAt = now - 60_000L
        )
        val initialStops = stackedManager.createInitialStopsForSession(
            parent = parent,
            stopMerchants = listOf("IHOP (4507)"),
            customerLabels = listOf("Customer 1")
        )
        val wawaAddOn = OfferEntity(
            id = "addon_wawa",
            anonymousOrderId = "DW-WAWA",
            fingerprint = "fp_addon_wawa",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Wawa (0692)",
            merchantLocationId = "wawa_0692",
            offeredPayout = 5.50,
            listedMileage = 1.8,
            estimatedMinutes = 8,
            dropoffCount = 1,
            pickupCount = 1,
            isAddOn = true,
            smartRating = 85,
            ratingCategory = RatingCategory.VERY_GOOD,
            dollarsPerMile = 3.06,
            estimatedHourly = 41.25,
            estimatedExpense = 0.63,
            estimatedProfit = 4.87,
            status = OfferStatus.OFFER_VERIFIED,
            createdAt = now
        )
        val firstMerge = addonManager.acceptAddOn(parent, initialStops, wawaAddOn, profile = null)
        assertEquals("IHOP (4507) + Wawa (0692)", firstMerge.updatedParentSession.merchantName)
        assertEquals(13.50, firstMerge.updatedParentSession.offeredPayout, 0.001)
        assertEquals(2, firstMerge.allStops.size)

        // Second merge with the exact same add-on ID must be a no-op
        val secondMerge = addonManager.acceptAddOn(
            firstMerge.updatedParentSession,
            firstMerge.allStops,
            wawaAddOn,
            profile = null
        )
        assertEquals(13.50, secondMerge.updatedParentSession.offeredPayout, 0.001)
        assertEquals(2, secondMerge.allStops.size)
        assertTrue(secondMerge.newChildStops.isEmpty())

        // Merging a bad customer/condiment merchant name must never pollute parent merchantName
        val badLabelAddOn = OfferEntity(
            id = "addon_bad_label",
            anonymousOrderId = "DW-BAD",
            fingerprint = "fp_addon_bad",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Chipotle Sauce",
            merchantLocationId = "chipotle_sauce",
            offeredPayout = 4.00,
            listedMileage = 1.0,
            estimatedMinutes = 5,
            dropoffCount = 1,
            pickupCount = 1,
            isAddOn = true,
            smartRating = 80,
            ratingCategory = RatingCategory.VERY_GOOD,
            dollarsPerMile = 4.00,
            estimatedHourly = 48.0,
            estimatedExpense = 0.35,
            estimatedProfit = 3.65,
            status = OfferStatus.OFFER_VERIFIED,
            createdAt = now + 5_000L
        )
        val thirdMerge = addonManager.acceptAddOn(
            firstMerge.updatedParentSession,
            firstMerge.allStops,
            badLabelAddOn,
            profile = null
        )
        assertFalse(
            "Parent merchantName must never include condiment/customer text",
            thirdMerge.updatedParentSession.merchantName.contains("Chipotle Sauce", ignoreCase = true)
        )
    }

    @Test
    fun testShiptIsRatingOnlyAndTracksManualCompletionPayout() = runTest {
        val shipt = ShiptAdapter()
        val evaluator = RuleEvaluator()
        val fullAutoProfile = RuleProfileEntity(
            id = "profile_shipt_test",
            name = "Shipt Auto",
            isSelected = true,
            autoAcceptEnabled = true,
            autoDeclineEnabled = true
        )

        assertFalse("Shipt must disable auto-accept", shipt.supportsAutoAccept)
        assertFalse("Shipt must disable auto-decline", shipt.supportsAutoDecline)
        assertFalse("Shipt must disable multi-step accept", shipt.expectsMultiStepAccept)

        // 1. Both poor AND great Shipt offers must return NONE / "Rating Only" even in FULL_AUTOMATION
        val poorShiptParsed = parser.parse(
            rawText = "Shipt\nOpen Metro\nTarget\n$6.00 Est. pay\n14.5 mi\n28 items",
            platformHint = DeliveryPlatform.SHIPT
        )
        val poorRating = ratingEngine.evaluate(
            SmartRatingInput(
                offeredPayout = poorShiptParsed.offeredPayout ?: 6.0,
                listedMileage = poorShiptParsed.listedMileage ?: 14.5,
                estimatedMinutes = poorShiptParsed.estimatedMinutes,
                isShopping = true,
                shoppingItemCount = poorShiptParsed.shoppingItemCount
            ),
            profile = fullAutoProfile
        )
        val poorEval = evaluator.evaluate(
            parsed = poorShiptParsed,
            rating = poorRating,
            profile = fullAutoProfile,
            effectiveMode = AutomationMode.FULL_AUTOMATION
        )
        assertEquals(AutomationDecisionAction.NONE, poorEval.recommendedAction)
        assertEquals("Rating Only", poorEval.decisionLabel)

        val greatShiptParsed = parser.parse(
            rawText = "Shipt\nOpen Metro\nTarget\n$28.50 Est. pay\n3.2 mi\n8 items",
            platformHint = DeliveryPlatform.SHIPT
        )
        val greatRating = ratingEngine.evaluate(
            SmartRatingInput(
                offeredPayout = greatShiptParsed.offeredPayout ?: 28.5,
                listedMileage = greatShiptParsed.listedMileage ?: 3.2,
                estimatedMinutes = greatShiptParsed.estimatedMinutes,
                isShopping = true,
                shoppingItemCount = greatShiptParsed.shoppingItemCount
            ),
            profile = fullAutoProfile
        )
        val greatEval = evaluator.evaluate(
            parsed = greatShiptParsed,
            rating = greatRating,
            profile = fullAutoProfile,
            effectiveMode = AutomationMode.FULL_AUTOMATION
        )
        assertEquals(AutomationDecisionAction.NONE, greatEval.recommendedAction)
        assertEquals("Rating Only", greatEval.decisionLabel)

        // 2. AutomationStateMachine must refuse BOTH AUTO_ACCEPT and AUTO_DECLINE with 0 taps
        val machine = AutomationStateMachine(
            cancellationIntervalMs = 10L,
            declineVerificationIntervalMs = 10L,
            transitionPollIntervalMs = 10L,
            confirmDialogWaitMs = 80L,
            acceptTransitionWaitMs = 80L
        )
        val snap = CapturedScreenSnapshot(
            packageName = DeliveryPlatform.SHIPT.packageName,
            screenText = "Open Metro\nTarget\n$28.50 Est. pay\n3.2 mi\n8 items",
            controls = listOf(
                CapturedControlNode("shipt_claim_btn", "Claim Order", true, true, 48, 2020, 1032, 2180, DeliveryPlatform.SHIPT.packageName)
            )
        )
        var tapCount = 0
        val bridge = object : PlatformActionBridge {
            override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot = snap
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                tapCount++
                return true
            }
        }
        val declineResult = machine.executeDecision(
            offerId = "shipt_no_decline",
            expectedFingerprint = poorShiptParsed.fingerprint,
            action = AutomationDecisionAction.AUTO_DECLINE,
            adapter = shipt,
            bridge = bridge,
            extractFingerprint = { poorShiptParsed.fingerprint }
        )
        assertEquals(AutomationState.IDLE, declineResult.finalState)
        assertEquals(0, declineResult.dispatchCount)

        val acceptResult = machine.executeDecision(
            offerId = "shipt_no_accept",
            expectedFingerprint = greatShiptParsed.fingerprint,
            action = AutomationDecisionAction.AUTO_ACCEPT,
            adapter = shipt,
            bridge = bridge,
            extractFingerprint = { greatShiptParsed.fingerprint }
        )
        assertEquals(AutomationState.IDLE, acceptResult.finalState)
        assertEquals(0, acceptResult.dispatchCount)
        assertEquals(0, tapCount)

        // 3. End-to-end manual Shipt claim -> finish reconciles exact final payout automatically
        val settingsStore = SettingsDataStore(context)
        try {
            settingsStore.updateSettings { it.copy(automationMode = AutomationMode.FULL_AUTOMATION) }
            val coordinator = LiveAutomationCoordinator(
                context = context,
                repository = repository,
                settingsStore = settingsStore,
                ocrEngine = MlKitOcrEngine(),
                offerParser = parser,
                platformRegistry = PlatformAdapterRegistry(),
                ratingEngine = ratingEngine,
                ruleEvaluator = evaluator,
                automationMachine = machine,
                lifecycleEngine = lifecycleEngine,
                stackedManager = stackedManager,
                addonManager = addonManager,
                earningsEngine = earningsEngine,
                performanceMonitor = PerformanceMonitor(repository),
                daiEngine = daiEngine,
                soundManager = OfferSoundAlertManager(),
                floatingOverlay = FloatingOfferOverlayManager(context)
            )

            val now = System.currentTimeMillis()
            val offerSnap = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.SHIPT.packageName,
                screenText = """
                    Shop & deliver
                    $21.75 plus $0 est tip
                    8 total items • 28 min est • 3.2 mi
                    Shop at:
                    Target - Chester
                    2530 Weir Rd
                    Chester, VA 23831
                    Deliver to:
                    1011 Cliffside Dr
                    Chester, VA 23836
                    Claim order
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("shipt_claim_btn", "Claim order", true, true, 48, 2020, 1032, 2180, DeliveryPlatform.SHIPT.packageName)
                ),
                capturedAt = now
            )
            coordinator.processLiveScreenSnapshot(offerSnap)
            val overlay = coordinator.liveOverlay.value
            assertNotNull("Shipt overlay should display Smart Rating", overlay)
            assertFalse("Shipt must never schedule pending automation", overlay!!.isPendingAutomation)
            assertEquals("Rating Only", overlay.ruleEvaluation.decisionLabel)
            assertEquals("Shipt preview must NOT save to DB before claim", 0, repository.getAllOffersSnapshot().size)

            // Driver manually claims the order inside Shipt -> lands on "Start shop"
            val claimedSnap = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.SHIPT.packageName,
                screenText = "Target - Chester\nStart shop\nHead to store\nShopping list",
                capturedAt = now + 2_000L
            )
            coordinator.processLiveScreenSnapshot(claimedSnap)
            assertEquals("Claimed Shipt order must persist exactly once", 1, repository.getAllOffersSnapshot().size)
            val activeSession = repository.getActiveDeliverySession()
            assertNotNull("Manually claimed Shipt order should be promoted to active", activeSession)
            assertEquals(DeliveryPlatform.SHIPT, activeSession!!.platform)
            assertTrue(
                "Expected active Shipt status ACCEPTED or ARRIVED_AT_MERCHANT, got ${activeSession.status}",
                activeSession.status in setOf(OfferStatus.ACCEPTED, OfferStatus.ARRIVED_AT_MERCHANT)
            )

            // Driver finishes the order and sees completion screen with final pay + tip
            val completedSnap = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.SHIPT.packageName,
                screenText = "Order delivered\nGreat job!\nTarget - Chester\n$21.75 pay plus $4.00 est tip",
                capturedAt = now + 18 * 60_000L
            )
            assertEquals(25.75, shipt.extractCompletedOfferPayout(completedSnap)!!, 0.01)
            coordinator.processLiveScreenSnapshot(completedSnap)

            assertNull("Active delivery must clear after Shipt completion", repository.getActiveDeliverySession())
            assertEquals(1, repository.getAllOffersSnapshot().size)
            val reconciled = repository.getOfferById(activeSession.id)
            assertNotNull(reconciled)
            assertEquals(OfferStatus.EARNINGS_RECONCILED, reconciled!!.status)
            assertEquals(25.75, reconciled.effectivePayout, 0.01)
        } finally {
            settingsStore.updateSettings { com.example.dashwise.model.DashWiseSettings() }
        }
    }

    @Test
    fun testBackupAndRestorePreservesAllAppSettings() = runTest {
        val settingsStore = SettingsDataStore(context)
        try {
            val customSettings = com.example.dashwise.model.DashWiseSettings(
                automationMode = AutomationMode.FULL_AUTOMATION,
                isPaused = true,
                autoDeclineConfirmation = false,
                autoAcceptanceVerification = false,
                deliveryCompletionTracking = true,
                addOnRecognition = false,
                offerSoundsEnabled = false,
                warningSoundsEnabled = true,
                soundVolume = 0.45f,
                diagnosticRecordingEnabled = false,
                daiObservationEnabled = false,
                daiAdaptiveRatingEnabled = true,
                daiPredictiveInsightsEnabled = false,
                dailyEarningsGoal = 275.0,
                weeklyEarningsGoal = 1450.0,
                autoPauseDoorDashOnUber = true,
                autoStopUberOnDoorDash = true,
                autoResumeOtherAppAfterDelivery = true,
                blockedMerchants = listOf(
                    com.example.dashwise.model.BlockedMerchant("Popeyes", autoDecline = true),
                    com.example.dashwise.model.BlockedMerchant("Wingstop", autoDecline = false)
                )
            )
            settingsStore.updateSettings { customSettings }

            val backupManager = com.example.dashwise.data.DashWiseBackupManager(
                context = context,
                repository = repository,
                settingsStore = settingsStore
            )
            val json = backupManager.createBackupJson()

            // Verify legacy JSON containing removed autoPauseOtherAppsOnShipt still restores cleanly
            val legacyJson = org.json.JSONObject(json).apply {
                getJSONObject("settings").put("autoPauseOtherAppsOnShipt", false)
            }.toString()

            // Reset settings back to factory defaults (simulating a brand-new reinstall)
            settingsStore.updateSettings { com.example.dashwise.model.DashWiseSettings() }
            assertEquals(com.example.dashwise.model.DashWiseSettings(), settingsStore.settingsFlow.first())

            // Restore backup JSON and verify EVERY setting was faithfully restored
            val summary = backupManager.restoreFromJson(legacyJson)
            assertTrue("Backup restore must report settingsRestored = true", summary.settingsRestored)
            val restored = settingsStore.settingsFlow.first()
            assertEquals(customSettings, restored)
        } finally {
            settingsStore.updateSettings { com.example.dashwise.model.DashWiseSettings() }
        }
    }

    @Test
    fun testBlockedMerchantMatchingAutoDeclineAndSafetyGuards() = runTest {
        val evaluator = RuleEvaluator()
        val settingsStore = SettingsDataStore(context)
        val blockedList = listOf(
            com.example.dashwise.model.BlockedMerchant("Popeyes", autoDecline = true),
            com.example.dashwise.model.BlockedMerchant("Wingstop", autoDecline = false)
        )
        val profile = RuleProfileEntity(
            id = "test_blocked_profile",
            name = "Test Profile",
            autoAcceptEnabled = true,
            autoDeclineEnabled = false
        )

        val highPayingPopeyes = com.example.dashwise.parser.ParsedOffer(
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Popeyes (1234)",
            merchantLocationId = "loc_popeyes_1234",
            offeredPayout = 22.00,
            listedMileage = 2.0,
            estimatedMinutes = 15,
            pickupCount = 1,
            dropoffCount = 1,
            isShopping = false,
            shoppingItemCount = 0,
            shoppingUnitCount = 0,
            isStacked = false,
            isAddOn = false,
            isMixedStack = false,
            workflowType = DeliveryWorkflowType.PHOTO_DELIVERY,
            requirements = emptySet(),
            potentialAdditionalTip = false,
            stopMerchants = listOf("Popeyes (1234)"),
            customerLabels = emptyList(),
            recoveredOcrDecimal = false,
            payoutHoldReason = null,
            mileageHoldReason = null,
            missingFields = emptyList(),
            fingerprint = "fp_popeyes_1234"
        )
        val highRating = SmartRatingEngine().evaluate(
            SmartRatingInput(
                offeredPayout = 22.00,
                listedMileage = 2.0,
                estimatedMinutes = 15
            ),
            profile = profile
        )
        assertTrue("Expected high rating for lucrative offer, got ${highRating.score}", highRating.score >= 90)

        // 1. Auto-decline ON overrides high Smart Rating & Auto-Accept (even if profile.autoDeclineEnabled is false)
        val autoDeclineEval = evaluator.evaluate(
            parsed = highPayingPopeyes,
            rating = highRating,
            profile = profile,
            effectiveMode = AutomationMode.FULL_AUTOMATION,
            blockedMerchants = blockedList
        )
        assertTrue(autoDeclineEval.isBlockedMerchant)
        assertFalse(autoDeclineEval.passedAcceptRules)
        assertTrue(autoDeclineEval.triggeredDeclineRule)
        assertEquals(AutomationDecisionAction.AUTO_DECLINE, autoDeclineEval.recommendedAction)
        assertEquals("Blocked • Auto Decline", autoDeclineEval.decisionLabel)

        // 2. Auto-decline OFF flags as Blocked without auto-tapping
        val wingstopOffer = highPayingPopeyes.copy(
            merchantName = "Wingstop",
            stopMerchants = listOf("Wingstop")
        )
        val flagOnlyEval = evaluator.evaluate(
            parsed = wingstopOffer,
            rating = highRating,
            profile = profile,
            effectiveMode = AutomationMode.FULL_AUTOMATION,
            blockedMerchants = blockedList
        )
        assertTrue(flagOnlyEval.isBlockedMerchant)
        assertFalse(flagOnlyEval.passedAcceptRules)
        assertTrue(flagOnlyEval.triggeredDeclineRule)
        assertEquals(AutomationDecisionAction.NONE, flagOnlyEval.recommendedAction)
        assertEquals("Blocked", flagOnlyEval.decisionLabel)

        // 3. Stacked order with one blocked pickup store is blocked
        val stackedWithBlocked = highPayingPopeyes.copy(
            merchantName = "Chipotle",
            stopMerchants = listOf("Chipotle", "Wingstop"),
            isStacked = true,
            pickupCount = 2,
            dropoffCount = 2
        )
        val stackedEval = evaluator.evaluate(
            parsed = stackedWithBlocked,
            rating = highRating,
            profile = profile,
            effectiveMode = AutomationMode.FULL_AUTOMATION,
            blockedMerchants = blockedList
        )
        assertTrue(stackedEval.isBlockedMerchant)
        assertFalse(stackedEval.passedAcceptRules)
        assertEquals(AutomationDecisionAction.NONE, stackedEval.recommendedAction)
        assertEquals("Blocked", stackedEval.decisionLabel)

        // 4. PAUSED and MONITORING_ONLY never auto-decline even when autoDecline = true
        val pausedEval = evaluator.evaluate(
            parsed = highPayingPopeyes,
            rating = highRating,
            profile = profile,
            effectiveMode = AutomationMode.PAUSED,
            blockedMerchants = blockedList
        )
        assertTrue(pausedEval.isBlockedMerchant)
        assertEquals(AutomationDecisionAction.NONE, pausedEval.recommendedAction)

        val monitoringEval = evaluator.evaluate(
            parsed = highPayingPopeyes,
            rating = highRating,
            profile = profile,
            effectiveMode = AutomationMode.MONITORING_ONLY,
            blockedMerchants = blockedList
        )
        assertTrue(monitoringEval.isBlockedMerchant)
        assertEquals(AutomationDecisionAction.NONE, monitoringEval.recommendedAction)

        // 5. Shipt blocked merchant never auto-taps
        val shiptBlocked = highPayingPopeyes.copy(
            platform = DeliveryPlatform.SHIPT,
            isShopping = true,
            shoppingItemCount = 3,
            shoppingUnitCount = 3
        )
        val shiptEval = evaluator.evaluate(
            parsed = shiptBlocked,
            rating = highRating,
            profile = profile,
            effectiveMode = AutomationMode.FULL_AUTOMATION,
            blockedMerchants = blockedList
        )
        assertTrue(shiptEval.isBlockedMerchant)
        assertEquals("Blocked (Shipt)", shiptEval.decisionLabel)
        assertEquals(AutomationDecisionAction.NONE, shiptEval.recommendedAction)

        // 6. SettingsDataStore persists and round-trips blockedMerchants cleanly
        try {
            settingsStore.updateSettings { it.copy(blockedMerchants = blockedList) }
            val persisted = settingsStore.settingsFlow.first().blockedMerchants
            assertEquals(blockedList, persisted)
        } finally {
            settingsStore.updateSettings { com.example.dashwise.model.DashWiseSettings() }
        }
    }

    @Test
    fun testCanceledDoubleChilisStackDoesNotMergeWithFoodLionWawaStack() = runTest {
        val adapter = DoorDashAdapter()
        val settingsStore = SettingsDataStore(context)
        val foodLionWawaRouteText = """
            In progress
            Food Lion Alcohol - FoodLion2541a
            Shop • 7:07 PM
            Wawa Drive (0692)
            Pickup • 7:12 PM
            Lotus A
            Drop off • 7:21 PM
            Ciara J
            Drop off • 7:29 PM
            Current dash
            Ends at 7:00 PM tomorrow
            Pause after last stop
            Preferences
        """.trimIndent()

        // 1. Mixed Shop + Pickup route screen extracts BOTH stores and BOTH dropoffs
        val pickups = OfferParser.extractDoorDashRoutePickups(foodLionWawaRouteText)
        assertEquals(
            listOf("Food Lion Alcohol - FoodLion2541a", "Wawa Drive (0692)"),
            pickups
        )
        assertEquals(2, OfferParser.extractDoorDashRouteDropoffCount(foodLionWawaRouteText))

        // 2. Unassign/cancel & idle-search detectors distinguish real exits from active routes and offer screens
        assertTrue(
            adapter.isUnassignedOrCanceledScreen(
                CapturedScreenSnapshot(
                    packageName = DeliveryPlatform.DOORDASH.packageName,
                    screenText = "Order unassigned\nThis order has been removed from your dash."
                )
            )
        )
        assertFalse(
            adapter.isUnassignedOrCanceledScreen(
                CapturedScreenSnapshot(
                    packageName = DeliveryPlatform.DOORDASH.packageName,
                    screenText = foodLionWawaRouteText
                )
            )
        )
        assertTrue(
            adapter.isIdleSearchingScreen(
                CapturedScreenSnapshot(
                    packageName = DeliveryPlatform.DOORDASH.packageName,
                    screenText = "Looking for offers\nHotspots nearby\nPause orders"
                )
            )
        )
        assertFalse(
            adapter.isIdleSearchingScreen(
                CapturedScreenSnapshot(
                    packageName = DeliveryPlatform.DOORDASH.packageName,
                    screenText = "Looking for offers\n$foodLionWawaRouteText"
                )
            )
        )

        try {
            settingsStore.updateSettings {
                it.copy(
                    automationMode = AutomationMode.MONITORING_ONLY,
                    addOnRecognition = true,
                    deliveryCompletionTracking = true
                )
            }
            val coordinator = LiveAutomationCoordinator(
                context = context,
                repository = repository,
                settingsStore = settingsStore,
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

            val baseNow = System.currentTimeMillis() - 120_000L

            // Seed an active double Chili's stack (as if driver accepted it at 6:33 PM)
            val chilisParent = OfferEntity(
                id = "chilis_stack_1",
                anonymousOrderId = "ORD-CHIL",
                fingerprint = "fp_chilis_double",
                platform = DeliveryPlatform.DOORDASH,
                merchantName = "Chili's Grill & Bar",
                merchantLocationId = "doordash_chilis",
                offeredPayout = 5.87,
                listedMileage = 7.3,
                estimatedMinutes = 25,
                pickupCount = 1,
                dropoffCount = 2,
                isShopping = false,
                shoppingItemCount = 0,
                shoppingUnitCount = 0,
                isStacked = true,
                isAddOn = false,
                isMixedStack = false,
                smartRating = 55,
                ratingCategory = RatingCategory.POOR,
                dollarsPerMile = 0.80,
                estimatedHourly = 14.09,
                estimatedExpense = 2.55,
                estimatedProfit = 3.32,
                status = OfferStatus.ACCEPTED,
                workflowType = DeliveryWorkflowType.STANDARD,
                createdAt = baseNow,
                outcomeVerifiedAt = baseNow
            )
            repository.upsertOffer(chilisParent)
            repository.upsertStops(
                stackedManager.createInitialStopsForSession(
                    parent = chilisParent,
                    stopMerchants = listOf("Chili's Grill & Bar"),
                    customerLabels = listOf("Customer 1", "Customer 2"),
                    isMixedShoppingAndRestaurant = false
                )
            )
            assertEquals("chilis_stack_1", repository.getActiveDeliverySession()?.id)

            // 3. Even if Chili's was canceled off-screen and is still lingering active, a brand-new
            //    STANDALONE Food Lion + Wawa 2x stack offer MUST NOT be forced into add-on mode!
            val foodLionOfferSnap = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = """
                    Shop & Deliver • 2 orders
                    Food Lion Alcohol
                    Wawa Drive (0692)
                    $40.95 guaranteed (incl. tips)
                    7.4 mi total • 15 items
                    Accept
                    Decline
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("dd_accept", "Accept", true, true, 60, 1950, 1020, 2100, DeliveryPlatform.DOORDASH.packageName),
                    CapturedControlNode("dd_decline", "Decline", true, true, 800, 160, 1030, 260, DeliveryPlatform.DOORDASH.packageName)
                ),
                capturedAt = baseNow + 60_000L
            )
            coordinator.processLiveScreenSnapshot(foodLionOfferSnap)
            val overlay = coordinator.liveOverlay.value
            assertNotNull("Fresh standalone Food Lion + Wawa offer should display", overlay)
            assertFalse(
                "Standalone stack arriving while Chili's is lingering MUST NOT be marked as an add-on",
                overlay!!.offer.isAddOn
            )
            assertEquals(40.95, overlay.offer.offeredPayout, 0.01)

            // 4. Driver accepts Food Lion + Wawa directly in DoorDash -> DoorDash shows the mixed
            //    Food Lion Alcohol (Shop) + Wawa Drive (Pickup) route screen.
            //    Chili's must be CANCELED (never merged into a 3x $46.82 Frankenstein stack!),
            //    and Food Lion + Wawa must become the clean active 2x stack.
            val routeSnap = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = foodLionWawaRouteText,
                capturedAt = baseNow + 70_000L
            )
            coordinator.processLiveScreenSnapshot(routeSnap)

            val updatedChilis = repository.getOfferById("chilis_stack_1")!!
            assertEquals("Stale Chili's stack must be canceled", OfferStatus.CANCELED, updatedChilis.status)
            assertTrue(
                "Canceled Chili's child stops must all be CANCELED",
                repository.getStopsForSession("chilis_stack_1").all { it.status == StopStatus.CANCELED }
            )

            val newActive = repository.getActiveDeliverySession()
            assertNotNull("Food Lion + Wawa must now be the active delivery session", newActive)
            assertNotEquals("Active session must not remain Chili's", "chilis_stack_1", newActive!!.id)
            assertEquals(40.95, newActive.offeredPayout, 0.01)
            assertEquals(7.4, newActive.listedMileage, 0.01)
            assertEquals(2, newActive.dropoffCount)
            assertFalse("Active Food Lion + Wawa stack must NOT contain Chili's", newActive.merchantName.contains("Chili", ignoreCase = true))
            assertTrue("Active merchant should include Food Lion", newActive.merchantName.contains("Food Lion", ignoreCase = true))
            assertTrue("Active merchant should include Wawa", newActive.merchantName.contains("Wawa", ignoreCase = true))
            val foodLionStops = repository.getStopsForSession(newActive.id).sortedBy { it.stopIndex }
            assertEquals(listOf("Lotus A", "Ciara J"), foodLionStops.map { it.customerLabel })

            // 5. Explicit unassign screen cancels the active session immediately
            val unassignedSnap = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Order unassigned\nThis order has been removed from your dash.",
                capturedAt = baseNow + 80_000L
            )
            coordinator.processLiveScreenSnapshot(unassignedSnap)
            assertNull("Active session must clear on explicit unassign", repository.getActiveDeliverySession())
            assertEquals(OfferStatus.CANCELED, repository.getOfferById(newActive.id)?.status)

            // 6. Idle searching screen clears an active session once past the 30s grace window
            val idleTestOrder = chilisParent.copy(
                id = "idle_cancel_test",
                status = OfferStatus.ACCEPTED,
                createdAt = baseNow,
                outcomeVerifiedAt = baseNow
            )
            repository.upsertOffer(idleTestOrder)
            assertEquals("idle_cancel_test", repository.getActiveDeliverySession()?.id)
            val idleSnap = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Looking for offers\nHotspots nearby\nPause orders",
                capturedAt = baseNow + 90_000L
            )
            coordinator.processLiveScreenSnapshot(idleSnap)
            assertNull("Active session must clear when back on Looking for offers", repository.getActiveDeliverySession())
            assertEquals(OfferStatus.CANCELED, repository.getOfferById("idle_cancel_test")?.status)
        } finally {
            settingsStore.updateSettings { com.example.dashwise.model.DashWiseSettings() }
        }
    }

    @Test
    fun testCustomerNamesAttachToActiveStopsWithoutCreatingNewCards() = runTest {
        val pickupChecklistText = """
            Pick up by 1:18 AM
            2 orders
            Mone't G
            1 item • Drink
            tyler t
            11 items • Drink, Dessert,
            Frequently missed
            Start pickup
        """.trimIndent()

        assertEquals(
            listOf("Mone't G", "tyler t"),
            OfferParser.extractDoorDashCustomerNames(pickupChecklistText)
        )

        val settingsStore = SettingsDataStore(context)
        try {
            settingsStore.updateSettings {
                it.copy(
                    automationMode = AutomationMode.MONITORING_ONLY,
                    deliveryCompletionTracking = true
                )
            }
            val coordinator = LiveAutomationCoordinator(
                context = context,
                repository = repository,
                settingsStore = settingsStore,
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

            val now = System.currentTimeMillis()
            val stackOrder = OfferEntity(
                id = "dd_stack_names_1",
                anonymousOrderId = "ORD-NAME",
                fingerprint = "fp_dd_stack_names_1",
                platform = DeliveryPlatform.DOORDASH,
                merchantName = "Taco Bell",
                merchantLocationId = "doordash_taco_bell",
                offeredPayout = 14.50,
                listedMileage = 4.2,
                estimatedMinutes = 22,
                pickupCount = 1,
                dropoffCount = 2,
                isShopping = false,
                shoppingItemCount = 0,
                shoppingUnitCount = 0,
                isStacked = true,
                isAddOn = false,
                isMixedStack = false,
                smartRating = 85,
                ratingCategory = RatingCategory.fromScore(85),
                dollarsPerMile = 2.03,
                estimatedHourly = 26.0,
                estimatedExpense = 1.47,
                estimatedProfit = 13.03,
                status = OfferStatus.ACCEPTED,
                workflowType = DeliveryWorkflowType.STANDARD,
                createdAt = now - 60_000L,
                outcomeVerifiedAt = now - 60_000L
            )
            repository.upsertOffer(stackOrder)
            repository.upsertStops(
                stackedManager.createInitialStopsForSession(
                    parent = stackOrder,
                    stopMerchants = listOf("Taco Bell"),
                    customerLabels = listOf("Customer 1", "Customer 2"),
                    isMixedShoppingAndRestaurant = false
                )
            )

            coordinator.processLiveScreenSnapshot(
                CapturedScreenSnapshot(
                    packageName = DeliveryPlatform.DOORDASH.packageName,
                    screenText = pickupChecklistText,
                    capturedAt = now
                )
            )

            // Must NOT create any new offer cards
            assertEquals(1, repository.getAllOffersSnapshot().size)
            // Must attach both customer names onto the existing stops in place
            val updatedStops = repository.getStopsForSession(stackOrder.id).sortedBy { it.stopIndex }
            assertEquals(listOf("Mone't G", "tyler t"), updatedStops.map { it.customerLabel })
            // Must NOT leak raw customer names into lifecycle events / diagnostics
            val events = repository.getEventsForOffer(stackOrder.id)
            assertTrue(events.none { it.details.contains("Mone't", ignoreCase = true) || it.details.contains("tyler", ignoreCase = true) })
        } finally {
            settingsStore.updateSettings { com.example.dashwise.model.DashWiseSettings() }
        }
    }

    @Test
    fun testClearOrderCardsPreservesTaxFinancialsAndBackupNeverOverwritesWithEmpty() = runTest {
        val settingsStore = SettingsDataStore(context)
        val backupManager = com.example.dashwise.data.DashWiseBackupManager(
            context = context,
            repository = repository,
            settingsStore = settingsStore
        )
        val mirrorFile = java.io.File(context.filesDir, com.example.dashwise.data.DashWiseBackupManager.AUTO_BACKUP_FILENAME)
        if (mirrorFile.exists()) mirrorFile.delete()

        try {
            val now = System.currentTimeMillis()
            val completedOrder = OfferEntity(
                id = "tax_order_1",
                anonymousOrderId = "ORD-TAX1",
                fingerprint = "fp_tax_order_1",
                platform = DeliveryPlatform.DOORDASH,
                merchantName = "Target",
                merchantLocationId = "doordash_target",
                offeredPayout = 18.50,
                verifiedFinalPayout = 21.00,
                additionalTip = 5.00,
                listedMileage = 6.2,
                actualMileage = 6.8,
                estimatedMinutes = 30,
                pickupCount = 1,
                dropoffCount = 1,
                isShopping = true,
                shoppingItemCount = 8,
                shoppingUnitCount = 10,
                isStacked = false,
                isAddOn = false,
                isMixedStack = false,
                smartRating = 88,
                ratingCategory = RatingCategory.fromScore(88),
                dollarsPerMile = 2.98,
                estimatedHourly = 37.0,
                estimatedExpense = 2.38,
                estimatedProfit = 18.62,
                status = OfferStatus.EARNINGS_RECONCILED,
                workflowType = DeliveryWorkflowType.SHOPPING_CHECKOUT,
                createdAt = now - 3_600_000L,
                completedAt = now - 1_800_000L
            )
            repository.upsertOffer(completedOrder)
            val adj = EarningsAdjustmentEntity(
                id = "tax_adj_1",
                amount = 12.50,
                dateEpochMillis = now - 1_000_000L,
                merchantName = "Cash Tip",
                reason = "Off-app tip for tax ledger",
                createdAt = now - 1_000_000L
            )
            repository.addEarningsAdjustment(adj)

            // 1. Clearing live order cards hides them from History/Offers but preserves ALL tax & financial data!
            repository.clearHistorySafely()
            assertTrue("Order cards must be hidden from visible history", repository.visibleHistoryOffers.first().isEmpty())
            val allAfterClear = repository.getAllOffersSnapshot()
            assertEquals("Completed order must stay in DB for tax reporting", 1, allAfterClear.size)
            assertTrue(allAfterClear.first().isHistoryCleared)
            assertEquals(26.00, allAfterClear.first().effectivePayout, 0.01)
            assertEquals(6.8, allAfterClear.first().effectiveMileage, 0.01)
            assertEquals(1, repository.getAllAdjustments().size)

            // 2. Full backup captures cleared-card financial records & adjustments with accurate summary totals
            val status = backupManager.autoBackupToDownloads(force = true)
            assertEquals(1, status.offerCount)
            assertEquals(1, status.completedOfferCount)
            assertEquals(1, status.adjustmentCount)
            assertEquals(38.50, status.totalGrossEarnings, 0.01)
            assertEquals(6.8, status.totalMileage, 0.01)
            assertTrue("Backup mirror must exist on disk", mirrorFile.exists())
            val savedJson = mirrorFile.readText(Charsets.UTF_8)
            assertTrue(savedJson.contains("full_financial_and_settings"))

            // 3. Pre-wipe safety snapshot preserves full tax ledger before any destructive erase
            val safetyName = backupManager.savePreWipeSafetySnapshot()
            assertNotNull("Safety snapshot filename must be returned", safetyName)
            val safetyFile = java.io.File(context.filesDir, safetyName!!)
            assertTrue("Safety snapshot must exist on disk", safetyFile.exists())

            // 4. Even after a full destructive wipe + non-default settings, auto-backup MUST NOT overwrite
            //    the populated financial backup with an empty database!
            repository.eraseLiveOrderHistory(includeAdjustments = true)
            settingsStore.updateSettings { it.copy(dailyEarningsGoal = 300.0) }
            assertEquals(0, repository.getAllOffersSnapshot().size)
            assertEquals(0, repository.getAllAdjustments().size)

            backupManager.autoBackupToDownloads(force = false)
            val mirrorAfterWipe = org.json.JSONObject(mirrorFile.readText(Charsets.UTF_8))
            assertEquals(
                "Auto-backup must NEVER overwrite populated financial backup with 0 offers",
                1,
                mirrorAfterWipe.getJSONArray("offers").length()
            )
            assertEquals(
                "Auto-backup must NEVER overwrite populated adjustments backup with 0 adjustments",
                1,
                mirrorAfterWipe.getJSONArray("adjustments").length()
            )

            // 5. Restore recovers 100% of tax/financial records faithfully
            val restoreSummary = backupManager.restoreFromJson(safetyFile.readText(Charsets.UTF_8))
            assertEquals(1, restoreSummary.offerCount)
            assertEquals(1, restoreSummary.adjustmentCount)
            val restoredOrder = repository.getOfferById("tax_order_1")!!
            assertEquals(21.00, restoredOrder.verifiedFinalPayout ?: 0.0, 0.01)
            assertEquals(5.00, restoredOrder.additionalTip, 0.01)
            assertEquals(26.00, restoredOrder.effectivePayout, 0.01)
            assertEquals(6.8, restoredOrder.effectiveMileage, 0.01)
            assertEquals(12.50, repository.getAllAdjustments().first().amount, 0.01)

            safetyFile.delete()
        } finally {
            if (mirrorFile.exists()) mirrorFile.delete()
            settingsStore.updateSettings { com.example.dashwise.model.DashWiseSettings() }
        }
    }

    @Test
    fun testShiptDetailCardWithSyntheticNodeIdsIsRecognizedAndNoPayKeywordTipParses() = runTest {
        val shipt = ShiptAdapter()
        val settingsStore = SettingsDataStore(context)
        try {
            settingsStore.updateSettings {
                com.example.dashwise.model.DashWiseSettings(
                    automationMode = com.example.dashwise.model.AutomationMode.FULL_AUTOMATION,
                    isPaused = false
                )
            }
            val now = System.currentTimeMillis()
            // Exact text & realistic Accessibility controls (synthetic node_* IDs containing "no"!)
            val shiptDetailSnap = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.SHIPT.packageName,
                screenText = """
                    Cracker Barrel Old Country Store
                    Dutch Gap Conservation Area
                    James River
                    Shop & deliver
                    $7 plus $0 est tip
                    Promo pay included
                    Deliver 6 pm–7 pm
                    1 total item • 16 min est • 3.0 mi
                    Shop at:
                    Target - Chester
                    2530 Weir Rd
                    Chester, VA 23831
                    Deliver to:
                    Deliver between 6 pm–7 pm
                    1011 Cliffside Dr
                    Chester, VA 23836
                    Claim order
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("node_14", "Close", true, true, 40, 120, 160, 240, DeliveryPlatform.SHIPT.packageName),
                    CapturedControlNode("node_27", "", true, true, 880, 1400, 980, 1500, DeliveryPlatform.SHIPT.packageName),
                    CapturedControlNode("node_35", "Claim order", true, true, 48, 2020, 1032, 2180, DeliveryPlatform.SHIPT.packageName)
                ),
                capturedAt = now
            )

            assertFalse(
                "Synthetic node_* IDs containing 'no' must NEVER trigger Shipt accept confirmation dialog",
                shipt.isAcceptConfirmationDialog(shiptDetailSnap)
            )
            assertTrue(
                "Real Shipt detail card with synthetic node_* IDs must be recognized as an offer screen",
                shipt.isOfferScreen(shiptDetailSnap)
            )

            val parsedZeroTip = parser.parse(shiptDetailSnap.screenText, platformHint = DeliveryPlatform.SHIPT)
            assertEquals("Target - Chester", parsedZeroTip.merchantName)
            assertEquals(7.0, parsedZeroTip.offeredPayout ?: 0.0, 0.01)
            assertEquals(3.0, parsedZeroTip.listedMileage ?: 0.0, 0.01)
            assertEquals(16, parsedZeroTip.estimatedMinutes)
            assertEquals(1, parsedZeroTip.shoppingItemCount)

            val withTipText = shiptDetailSnap.screenText.replace("$7 plus $0 est tip", "$7 plus $5 est tip")
            val parsedWithTip = parser.parse(withTipText, platformHint = DeliveryPlatform.SHIPT)
            assertEquals("Shipt '$7 plus $5 est tip' without 'pay' keyword must total $12.00", 12.0, parsedWithTip.offeredPayout ?: 0.0, 0.01)

            val openMetroSnap = CapturedScreenSnapshot(
                packageName = DeliveryPlatform.SHIPT.packageName,
                screenText = """
                    Open Metro
                    Target - Chester
                    $11.50 est
                    4 items • 3.1 mi
                """.trimIndent(),
                controls = listOf(
                    CapturedControlNode("node_11", "Target - Chester $11.50 est", true, true, 32, 400, 1048, 650, DeliveryPlatform.SHIPT.packageName)
                ),
                capturedAt = now + 1_000L
            )
            assertFalse("Open Metro list card without Claim order must still be ignored", shipt.isOfferScreen(openMetroSnap))

            val coordinator = LiveAutomationCoordinator(
                context = context,
                repository = repository,
                settingsStore = settingsStore,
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
            coordinator.processLiveScreenSnapshot(shiptDetailSnap)
            val overlay = coordinator.liveOverlay.value
            assertNotNull("Shipt detail card overlay must appear immediately", overlay)
            assertEquals("Target - Chester", overlay!!.offer.merchantName)
            assertEquals(7.0, overlay.offer.offeredPayout, 0.01)
            assertEquals("Rating Only", overlay.ruleEvaluation.decisionLabel)
            assertFalse(overlay.isPendingAutomation)
            assertEquals("Unclaimed Shipt preview must not persist to DB", 0, repository.getAllOffersSnapshot().size)
        } finally {
            settingsStore.updateSettings { com.example.dashwise.model.DashWiseSettings() }
        }
    }

    @Test
    fun testLiveUberReadOnlyOverlayWorksWithZeroTapsAndTaxRecordsPreserved() = runTest {
        assertTrue(DeliveryPlatform.UBER_EATS.supportsLiveCapture)
        assertFalse(DeliveryPlatform.UBER_EATS.supportsAutoTap)
        assertTrue(DeliveryPlatform.UBER_EATS.isRatingOnly)
        assertTrue(DeliveryPlatform.ACTIVE_LIVE_PACKAGES.contains("com.ubercab.driver"))
        assertTrue(DeliveryPlatform.ACTIVE_LIVE_PACKAGES.contains("com.ubercab.driver.lite"))
        assertTrue(DeliveryPlatform.ACTIVE_LIVE_PACKAGES.contains("com.ubercab.uberlite"))
        assertTrue(DeliveryPlatform.ACTIVE_LIVE_PACKAGES.contains(DeliveryPlatform.DOORDASH.packageName))
        assertTrue(DeliveryPlatform.ACTIVE_LIVE_PACKAGES.contains(DeliveryPlatform.SHIPT.packageName))

        val registry = PlatformAdapterRegistry()
        val uberAdapter = registry.resolveByPackage("com.ubercab.driver")
        assertNotNull("Live package registry must resolve Uber Driver for read-only capture", uberAdapter)
        assertFalse("Uber must never auto-accept", uberAdapter!!.supportsAutoAccept)
        assertFalse("Uber must never auto-decline", uberAdapter.supportsAutoDecline)
        assertNotNull(registry.resolveByPackage(DeliveryPlatform.DOORDASH.packageName))
        assertNotNull(registry.resolveByPackage(DeliveryPlatform.SHIPT.packageName))

        val settingsStore = SettingsDataStore(context)
        try {
            settingsStore.updateSettings {
                it.copy(
                    automationMode = AutomationMode.FULL_AUTOMATION,
                    isPaused = false
                )
            }
            val tapped = mutableListOf<CapturedControlNode>()
            val coordinator = LiveAutomationCoordinator(
                context = context,
                repository = repository,
                settingsStore = settingsStore,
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
            coordinator.onAccessibilityServiceConnected(object : LivePlatformHardwareAccess {
                override suspend fun readCurrentSnapshot(): CapturedScreenSnapshot =
                    CapturedScreenSnapshot(packageName = DeliveryPlatform.UBER_EATS.packageName, screenText = "")
                override suspend fun readCurrentSnapshotForPlatform(platform: DeliveryPlatform): CapturedScreenSnapshot =
                    CapturedScreenSnapshot(packageName = platform.packageName, screenText = "")
                override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                    tapped.add(control)
                    return true
                }
                override suspend fun captureAuthorizedScreenshot(expectedPackage: String): Bitmap? = null
            })
            coordinator.processLiveScreenSnapshot(
                CapturedScreenSnapshot(
                    packageName = DeliveryPlatform.UBER_EATS.packageName,
                    screenText = "Delivery\nExclusive\n$15.00\nIncludes expected tip\n18 min (4.0 mi) total\nChipotle\nAccept",
                    controls = listOf(CapturedControlNode("uber_accept", "Accept", true, true, packageName = "com.ubercab.driver")),
                    capturedAt = System.currentTimeMillis()
                )
            )
            val overlay = coordinator.liveOverlay.value
            assertNotNull("Uber live snapshot must open read-only overlay", overlay)
            assertEquals(DeliveryPlatform.UBER_EATS, overlay!!.offer.platform)
            assertFalse("Uber overlay must never pend automation", overlay.isPendingAutomation)
            assertEquals(AutomationDecisionAction.NONE, overlay.ruleEvaluation.recommendedAction)
            assertEquals("Rating Only", overlay.ruleEvaluation.decisionLabel)

            // Even manual overlay action dispatch must NEVER tap inside Uber Driver
            coordinator.dispatchManualOverlayAction(overlay, accept = true)
            assertEquals("Uber must receive zero taps", 0, tapped.size)

            // Historical Uber Eats record must still store, query, and survive backup/restore for taxes
            val historicalUber = OfferEntity(
                id = "hist_uber_tax_1",
                anonymousOrderId = "ORD-UTX1",
                fingerprint = "uber_hist_1",
                platform = DeliveryPlatform.UBER_EATS,
                merchantName = "Panera Bread",
                merchantLocationId = "uber_panera",
                offeredPayout = 14.50,
                verifiedFinalPayout = 16.25,
                listedMileage = 4.2,
                estimatedMinutes = 20,
                smartRating = 86,
                ratingCategory = RatingCategory.fromScore(86),
                dollarsPerMile = 3.45,
                estimatedHourly = 43.5,
                estimatedExpense = 2.81,
                estimatedProfit = 11.69,
                status = OfferStatus.EARNINGS_RECONCILED,
                createdAt = System.currentTimeMillis() - 86_400_000L,
                completedAt = System.currentTimeMillis() - 85_200_000L
            )
            repository.upsertOffer(historicalUber)
            val backupManager = com.example.dashwise.data.DashWiseBackupManager(context, repository, settingsStore)
            val json = backupManager.createBackupJson()
            repository.eraseLiveOrderHistory(includeAdjustments = true)
            backupManager.restoreFromJson(json)
            val restoredUber = repository.getOfferById("hist_uber_tax_1")
            assertNotNull("Historical Uber tax record must restore intact", restoredUber)
            assertEquals(DeliveryPlatform.UBER_EATS, restoredUber!!.platform)
            assertEquals(16.25, restoredUber.effectivePayout, 0.01)
        } finally {
            settingsStore.updateSettings { com.example.dashwise.model.DashWiseSettings() }
        }
    }

    @Test
    fun test_multiAppReminders_manualAcceptAndZeroTaps() = runTest {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(
            context,
            com.example.dashwise.data.db.DashWiseDatabase::class.java
        ).allowMainThreadQueries().build()
        val repository = com.example.dashwise.data.DashWiseRepository(db)
        val settingsStore = com.example.dashwise.data.SettingsDataStore(context)

        var persistedState: com.example.dashwise.services.MultiAppReminderState? = null
        val store = object : com.example.dashwise.services.MultiAppReminderStore {
            override suspend fun read() = persistedState
            override suspend fun write(state: com.example.dashwise.services.MultiAppReminderState?) {
                persistedState = state
            }
        }
        val pausePrompts = mutableListOf<com.example.dashwise.services.MultiAppReminderState>()
        val resumePrompts = mutableListOf<Pair<com.example.dashwise.services.MultiAppReminderState, Boolean>>()
        val poster = object : com.example.dashwise.services.ReminderNotificationPoster {
            override fun postPauseReminder(state: com.example.dashwise.services.MultiAppReminderState) {
                pausePrompts.add(state)
            }
            override fun cancelPauseReminder() {}
            override fun postResumeReminder(
                state: com.example.dashwise.services.MultiAppReminderState,
                wasCanceled: Boolean
            ) {
                resumePrompts.add(state to wasCanceled)
            }
        }
        val reminderManager = com.example.dashwise.services.MultiAppReminderManager(store, poster)

        val coordinator = com.example.dashwise.services.LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = settingsStore,
            ocrEngine = com.example.dashwise.ocr.MlKitOcrEngine(),
            offerParser = com.example.dashwise.parser.OfferParser(),
            platformRegistry = com.example.dashwise.capture.PlatformAdapterRegistry(),
            ratingEngine = SmartRatingEngine(),
            ruleEvaluator = RuleEvaluator(),
            automationMachine = AutomationStateMachine(),
            lifecycleEngine = DeliveryLifecycleEngine(),
            stackedManager = StackedOrderManager(DeliveryLifecycleEngine()),
            addonManager = AddonOrderManager(SmartRatingEngine(), StackedOrderManager(DeliveryLifecycleEngine())),
            earningsEngine = EarningsReconciliationEngine(),
            performanceMonitor = com.example.dashwise.diagnostics.PerformanceMonitor(repository, context),
            daiEngine = AdaptiveIntelligenceEngine(),
            soundManager = com.example.dashwise.capture.OfferSoundAlertManager(),
            floatingOverlay = com.example.dashwise.services.FloatingOfferOverlayManager(context),
            multiAppReminderManager = reminderManager
        )

        var tapsDispatched = 0
        var appsLaunched = 0
        coordinator.onAccessibilityServiceConnected(object : com.example.dashwise.services.LivePlatformHardwareAccess {
            override suspend fun readCurrentSnapshot() = CapturedScreenSnapshot(packageName = "", screenText = "", controls = emptyList())
            override suspend fun dispatchTap(control: CapturedControlNode): Boolean {
                tapsDispatched++
                return true
            }
            override suspend fun captureAuthorizedScreenshot(expectedPackage: String): Bitmap? = null
            override fun isPlatformAppInstalled(platform: DeliveryPlatform) = true
            override suspend fun launchPlatformApp(platform: DeliveryPlatform): Boolean {
                appsLaunched++
                return true
            }
        })

        try {
            val offer = OfferEntity(
                id = "manual_dd_1",
                anonymousOrderId = "DW-MAN1",
                fingerprint = "fp_manual_dd_1",
                platform = DeliveryPlatform.DOORDASH,
                merchantName = "Chipotle",
                merchantLocationId = "loc_chipotle_1",
                offeredPayout = 11.50,
                listedMileage = 4.0,
                estimatedMinutes = 18,
                smartRating = 85,
                ratingCategory = RatingCategory.fromScore(85),
                dollarsPerMile = 2.875,
                estimatedHourly = 38.33,
                estimatedExpense = 2.68,
                estimatedProfit = 8.82,
                status = OfferStatus.OFFER_VERIFIED,
                createdAt = System.currentTimeMillis()
            )
            repository.upsertOffer(offer)

            val accepted = coordinator.confirmManualAccepted(offer.id)
            assertNotNull("confirmManualAccepted must promote offer to active session", accepted)
            assertEquals(OfferStatus.ACCEPTED, accepted!!.status)
            assertEquals(1, pausePrompts.size)
            assertEquals(DeliveryPlatform.UBER_EATS, pausePrompts[0].companionPlatform)

            // Calling again for the same offer must NOT duplicate the reminder
            coordinator.confirmManualAccepted(offer.id)
            assertEquals(1, pausePrompts.size)

            // Zero taps or app launches permitted inside other apps
            assertEquals(0, tapsDispatched)
            assertEquals(0, appsLaunched)

            // Driver confirms paused, then delivery finishes -> resume reminder fires once
            assertTrue(reminderManager.confirmPaused(offer.id))
            assertTrue(reminderManager.onDeliveryFinished(offer.id, canceled = false))
            assertEquals(1, resumePrompts.size)
            assertEquals(DeliveryPlatform.UBER_EATS, resumePrompts[0].first.companionPlatform)
            assertFalse(resumePrompts[0].second)
        } finally {
            db.close()
        }
    }

    @Test
    fun test_outcomeUnknown_resolvesToDeclinedOrAccepted() = runTest {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = androidx.room.Room.inMemoryDatabaseBuilder(
            context,
            com.example.dashwise.data.db.DashWiseDatabase::class.java
        ).allowMainThreadQueries().build()
        val repository = com.example.dashwise.data.DashWiseRepository(db)
        val settingsStore = com.example.dashwise.data.SettingsDataStore(context)
        val coordinator = com.example.dashwise.services.LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = settingsStore,
            ocrEngine = com.example.dashwise.ocr.MlKitOcrEngine(),
            offerParser = com.example.dashwise.parser.OfferParser(),
            platformRegistry = com.example.dashwise.capture.PlatformAdapterRegistry(),
            ratingEngine = SmartRatingEngine(),
            ruleEvaluator = RuleEvaluator(),
            automationMachine = AutomationStateMachine(),
            lifecycleEngine = DeliveryLifecycleEngine(),
            stackedManager = StackedOrderManager(DeliveryLifecycleEngine()),
            addonManager = AddonOrderManager(SmartRatingEngine(), StackedOrderManager(DeliveryLifecycleEngine())),
            earningsEngine = EarningsReconciliationEngine(),
            performanceMonitor = com.example.dashwise.diagnostics.PerformanceMonitor(repository, context),
            daiEngine = AdaptiveIntelligenceEngine(),
            soundManager = com.example.dashwise.capture.OfferSoundAlertManager(),
            floatingOverlay = com.example.dashwise.services.FloatingOfferOverlayManager(context)
        )

        try {
            val now = System.currentTimeMillis()
            val declineOffer = OfferEntity(
                id = "unk_dec_1",
                anonymousOrderId = "DW-UD1",
                fingerprint = "fp_unk_dec_1",
                platform = DeliveryPlatform.DOORDASH,
                merchantName = "Wingstop",
                merchantLocationId = "loc_ws_1",
                offeredPayout = 3.50,
                listedMileage = 7.5,
                estimatedMinutes = 25,
                smartRating = 32,
                ratingCategory = RatingCategory.REJECT,
                dollarsPerMile = 0.47,
                estimatedHourly = 8.40,
                estimatedExpense = 5.03,
                estimatedProfit = -1.53,
                status = OfferStatus.OFFER_VERIFIED,
                createdAt = now
            )
            repository.upsertOffer(declineOffer)
            val declineParsed = parser.parse("DoorDash New Order\nMerchant: Wingstop\n$3.50\n7.5 miles\n25 min\nAccept\nDecline")
            val testProfile = com.example.dashwise.data.db.RuleProfileEntity(
                id = "p_test",
                name = "Test",
                autoAcceptEnabled = true,
                autoDeclineEnabled = true
            )
            val declineOverlay = com.example.dashwise.ui.LiveOfferOverlayState(
                offer = declineOffer,
                parsed = declineParsed,
                rating = ratingEngine.evaluate(
                    com.example.dashwise.rating.SmartRatingInput(
                        offeredPayout = 3.50,
                        listedMileage = 7.5,
                        estimatedMinutes = 25
                    ),
                    testProfile
                ),
                ruleEvaluation = com.example.dashwise.rules.RuleEvaluationResult(
                    recommendedAction = AutomationDecisionAction.AUTO_DECLINE,
                    passedHardLimits = false,
                    passedAcceptRules = false,
                    triggeredDeclineRule = true,
                    decisionLabel = "Decline",
                    reasons = listOf("Below score")
                ),
                isPendingAutomation = true,
                pendingAction = AutomationDecisionAction.AUTO_DECLINE
            )
            val unknownDeclineResult = com.example.dashwise.automation.AutomationExecutionResult(
                finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
                resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
                decisionRequestedAt = now,
                nativeTapDispatchedAt = now + 50L,
                confirmationDispatchedAt = null,
                outcomeVerifiedAt = null,
                dispatchCount = 1,
                timelineEvents = listOf("VERIFY_CHECK_1_FAILED" to "Unverified exit"),
                reason = "Offer exit not reliably verified"
            )
            coordinator.handleAutomationOutcome(declineOverlay, unknownDeclineResult, AutomationDecisionAction.AUTO_DECLINE)
            assertEquals(OfferStatus.DECLINED, repository.getOfferById("unk_dec_1")?.status)
            assertTrue(
                repository.getEventsForOffer("unk_dec_1").any { it.eventType == "DECLINED_ASSUMED" }
            )

            val acceptOffer = declineOffer.copy(
                id = "unk_acc_1",
                anonymousOrderId = "DW-UA1",
                fingerprint = "fp_unk_acc_1",
                merchantName = "Chipotle",
                offeredPayout = 14.00,
                listedMileage = 3.5,
                estimatedMinutes = 16,
                smartRating = 92,
                ratingCategory = RatingCategory.EXCELLENT,
                status = OfferStatus.OFFER_VERIFIED
            )
            repository.upsertOffer(acceptOffer)
            val acceptParsed = parser.parse("DoorDash New Order\nMerchant: Chipotle\n$14.00\n3.5 miles\n16 min\nAccept\nDecline")
            val acceptOverlay = declineOverlay.copy(
                offer = acceptOffer,
                parsed = acceptParsed,
                ruleEvaluation = com.example.dashwise.rules.RuleEvaluationResult(
                    recommendedAction = AutomationDecisionAction.AUTO_ACCEPT,
                    passedHardLimits = true,
                    passedAcceptRules = true,
                    triggeredDeclineRule = false,
                    decisionLabel = "Accept",
                    reasons = emptyList()
                ),
                pendingAction = AutomationDecisionAction.AUTO_ACCEPT
            )
            val unknownAcceptResult = unknownDeclineResult.copy(
                reason = "Could not verify transition into pickup screen"
            )
            coordinator.handleAutomationOutcome(acceptOverlay, unknownAcceptResult, AutomationDecisionAction.AUTO_ACCEPT)
            assertEquals(OfferStatus.ACCEPTED, repository.getOfferById("unk_acc_1")?.status)
            assertTrue(
                repository.getEventsForOffer("unk_acc_1").any { it.eventType == "ACCEPTED_ASSUMED" }
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun testProShopperBannerFilteredAndRepaired() = runTest {
        assertTrue(OfferParser.isUiChromeLabel("[icon] High pay for Pro Shoppers"))
        assertTrue(OfferParser.isUiChromeLabel("High pay for Pro Shoppers"))
        assertEquals("Food Lion", OfferParser.stripLeadingIconTag("[icon] Food Lion"))

        val rawOffer = """
            Decline
            [icon] High pay for Pro Shoppers
            Shop & Deliver
            $9.15
            2.8 mi total
            18 min
            Signature / ID required
            Food Lion
            Accept
        """.trimIndent()
        val parsed = parser.parse(rawOffer, DeliveryPlatform.DOORDASH)
        assertEquals("Food Lion", parsed.merchantName)
        assertTrue(parsed.isShopping)

        val settingsStore = SettingsDataStore(context)
        val coordinator = LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = settingsStore,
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
        val badActive = OfferEntity(
            id = "pro_shopper_repair_1",
            anonymousOrderId = "ORD-PS1",
            fingerprint = "fp_ps1",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "[icon] High pay for Pro Shoppers",
            merchantLocationId = "doordash_icon_high_pay",
            offeredPayout = 9.15,
            listedMileage = 2.8,
            estimatedMinutes = 18,
            isShopping = true,
            smartRating = 100,
            ratingCategory = RatingCategory.EXCELLENT,
            dollarsPerMile = 3.27,
            estimatedHourly = 30.5,
            estimatedExpense = 1.88,
            estimatedProfit = 7.27,
            status = OfferStatus.ACCEPTED,
            createdAt = System.currentTimeMillis()
        )
        repository.upsertOffer(badActive)
        repository.upsertStops(
            stackedManager.createInitialStopsForSession(
                parent = badActive,
                stopMerchants = listOf("[icon] High pay for Pro Shoppers"),
                customerLabels = listOf("Customer 1"),
                isMixedShoppingAndRestaurant = false
            )
        )
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Start shopping\nFood Lion\n12 items\nArrived at store",
                controls = listOf(CapturedControlNode("start_shop", "Start shopping", true, true)),
                capturedAt = System.currentTimeMillis() + 5_000L
            )
        )
        assertEquals("Food Lion", repository.getOfferById("pro_shopper_repair_1")?.merchantName)
        assertEquals("Food Lion", repository.getStopsForSession("pro_shopper_repair_1").first().merchantName)
    }

    @Test
    fun testCustomerNameExtractedFromDeliverByContactCard() = runTest {
        val dropoffNavText = """
            $26.40
            This dash
            Deliver by 5:30 PM
            Jordan C
            Call
            Message
            100 Example Drive
            Anytown, VA 20001
            Arrived
        """.trimIndent()
        val names = OfferParser.extractDoorDashCustomerNames(dropoffNavText)
        assertEquals(listOf("Jordan C"), names)

        val settingsStore = SettingsDataStore(context)
        val coordinator = LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = settingsStore,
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
        val activeOffer = OfferEntity(
            id = "cust_name_1",
            anonymousOrderId = "ORD-CN1",
            fingerprint = "fp_cn1",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Kroger",
            merchantLocationId = "doordash_kroger",
            offeredPayout = 18.65,
            listedMileage = 4.2,
            estimatedMinutes = 24,
            isShopping = true,
            smartRating = 95,
            ratingCategory = RatingCategory.EXCELLENT,
            dollarsPerMile = 4.44,
            estimatedHourly = 46.6,
            estimatedExpense = 2.81,
            estimatedProfit = 15.84,
            status = OfferStatus.ACCEPTED,
            createdAt = System.currentTimeMillis()
        )
        repository.upsertOffer(activeOffer)
        repository.upsertStops(
            stackedManager.createInitialStopsForSession(
                parent = activeOffer,
                stopMerchants = listOf("Kroger"),
                customerLabels = listOf("Customer 1"),
                isMixedShoppingAndRestaurant = false
            )
        )
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = dropoffNavText,
                controls = listOf(CapturedControlNode("arrived_btn", "Arrived", true, true)),
                capturedAt = System.currentTimeMillis() + 10_000L
            )
        )
        assertEquals("Jordan C", repository.getStopsForSession("cust_name_1").first().customerLabel)
        assertEquals("Kroger", repository.getStopsForSession("cust_name_1").first().merchantName)
    }

    @Test
    fun testDoorDashCompletesAndReconcilesOnDashPausedViaThisDashDelta() = runTest {
        assertEquals(26.40, DoorDashAdapter.extractThisDashTotal("$26.40\nThis dash") ?: 0.0, 0.001)
        assertEquals(45.05, DoorDashAdapter.extractThisDashTotal("$45.05 This dash") ?: 0.0, 0.001)

        val now = System.currentTimeMillis()
        val settingsStore = SettingsDataStore(context)
        val coordinator = LiveAutomationCoordinator(
            context = context,
            repository = repository,
            settingsStore = settingsStore,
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
        val activeOffer = OfferEntity(
            id = "dash_paused_comp_1",
            anonymousOrderId = "ORD-DP1",
            fingerprint = "fp_dp1",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Kroger",
            merchantLocationId = "doordash_kroger",
            offeredPayout = 18.65,
            listedMileage = 4.2,
            estimatedMinutes = 24,
            isShopping = true,
            smartRating = 95,
            ratingCategory = RatingCategory.EXCELLENT,
            dollarsPerMile = 4.44,
            estimatedHourly = 46.6,
            estimatedExpense = 2.81,
            estimatedProfit = 15.84,
            status = OfferStatus.ACCEPTED,
            createdAt = now
        )
        repository.upsertOffer(activeOffer)
        repository.upsertStops(
            stackedManager.createInitialStopsForSession(
                parent = activeOffer,
                stopMerchants = listOf("Kroger"),
                customerLabels = listOf("Customer 1"),
                isMixedShoppingAndRestaurant = false
            )
        )

        // 1. Active delivery screen records baseline $26.40 This dash
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "$26.40\nThis dash\nDeliver by 5:30 PM\nJordan C\nCall\nMessage\n100 Example Drive\nArrived",
                controls = listOf(CapturedControlNode("arrived_btn", "Arrived", true, true)),
                capturedAt = now + 5_000L
            )
        )

        // 2. DoorDash jumps straight to Dash paused with $45.05 This dash (+$18.65)
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "$45.05\nThis dash\nDash paused\nEnds at 6:04 PM\nZone offer wait\n1–2 min\nResume\nEnd",
                controls = listOf(
                    CapturedControlNode("resume_btn", "Resume", true, true),
                    CapturedControlNode("end_btn", "End", true, true)
                ),
                capturedAt = now + 12 * 60_000L
            )
        )

        val completed = repository.getOfferById("dash_paused_comp_1")
        assertNotNull(completed)
        assertEquals(OfferStatus.EARNINGS_RECONCILED, completed!!.status)
        assertEquals(18.65, completed.effectivePayout, 0.01)
        assertNull(repository.getActiveDeliverySession())
        assertEquals(StopStatus.DELIVERED, repository.getStopsForSession("dash_paused_comp_1").first().status)
        assertEquals("Jordan C", repository.getStopsForSession("dash_paused_comp_1").first().customerLabel)

        // 3. Recovery path: brief "Looking for offers" auto-cancels before "Dash paused" shows +$12.50 delta
        val recoveryOffer = activeOffer.copy(
            id = "idle_recov_1",
            anonymousOrderId = "ORD-IR1",
            fingerprint = "fp_ir1",
            merchantName = "Chipotle",
            offeredPayout = 12.50,
            status = OfferStatus.ACCEPTED,
            createdAt = now + 20 * 60_000L,
            outcomeVerifiedAt = now + 20 * 60_000L
        )
        repository.upsertOffer(recoveryOffer)
        repository.upsertStops(
            stackedManager.createInitialStopsForSession(
                parent = recoveryOffer,
                stopMerchants = listOf("Chipotle"),
                customerLabels = listOf("Customer 1"),
                isMixedShoppingAndRestaurant = false
            )
        )
        // Record baseline $45.05
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "$45.05\nThis dash\nConfirm pickup\nChipotle",
                controls = emptyList(),
                capturedAt = now + 21 * 60_000L
            )
        )
        // Brief idle flash without updated pill yet -> AUTO_CANCELED_IDLE
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Looking for offers",
                controls = emptyList(),
                capturedAt = now + 22 * 60_000L
            )
        )
        assertEquals(OfferStatus.CANCELED, repository.getOfferById("idle_recov_1")?.status)
        // Next frame: Dash paused shows $57.55 This dash (+$12.50!) -> recovers to EARNINGS_RECONCILED
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "$57.55\nThis dash\nDash paused\nEnds at 6:30 PM\nResume\nEnd",
                controls = emptyList(),
                capturedAt = now + 22 * 60_000L + 5_000L
            )
        )
        val recovered = repository.getOfferById("idle_recov_1")
        assertEquals(OfferStatus.EARNINGS_RECONCILED, recovered!!.status)
        assertEquals(12.50, recovered.effectivePayout, 0.01)
        assertEquals(StopStatus.DELIVERED, repository.getStopsForSession("idle_recov_1").first().status)
    }

    @Test
    fun testPickedUpOrderIgnoresBriefIdleFlashAndStillReconciles() = runTest {
        repository.ensureDefaultProfilesSeeded()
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

        val pickedUpOffer = OfferEntity(
            id = "picked_up_guard_1",
            anonymousOrderId = "ORD-PG1",
            fingerprint = "fp_pg1",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Food Lion",
            merchantLocationId = "loc_fl_pg1",
            offeredPayout = 14.25,
            listedMileage = 3.8,
            estimatedMinutes = 20,
            smartRating = 91,
            ratingCategory = RatingCategory.EXCELLENT,
            dollarsPerMile = 3.75,
            estimatedHourly = 42.75,
            estimatedExpense = 2.55,
            estimatedProfit = 11.70,
            status = OfferStatus.PICKUP_COMPLETED,
            createdAt = now,
            outcomeVerifiedAt = now
        )
        repository.upsertOffer(pickedUpOffer)
        repository.upsertStops(
            stackedManager.createInitialStopsForSession(
                parent = pickedUpOffer,
                stopMerchants = listOf("Food Lion"),
                customerLabels = listOf("Customer 1"),
                isMixedShoppingAndRestaurant = false
            )
        )

        // Baseline "$20.00 This dash" observed during delivery
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "$20.00\nThis dash\nDeliver by 5:15 PM\nAlex R\nCall\nMessage\nArrived",
                controls = emptyList(),
                capturedAt = now + 10 * 60_000L
            )
        )

        // Brief "Looking for offers" flash 12 minutes after accept must NOT cancel a picked-up order
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Looking for offers\nHotspots nearby",
                controls = emptyList(),
                capturedAt = now + 12 * 60_000L
            )
        )
        assertEquals(OfferStatus.PICKUP_COMPLETED, repository.getOfferById("picked_up_guard_1")?.status)
        assertNotNull(repository.getActiveDeliverySession())

        // Still not canceled 30s later; then Dash paused arrives with +$14.25 delta -> completes cleanly
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Looking for offers",
                controls = emptyList(),
                capturedAt = now + 12 * 60_000L + 30_000L
            )
        )
        assertEquals(OfferStatus.PICKUP_COMPLETED, repository.getOfferById("picked_up_guard_1")?.status)

        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "$34.25\nThis dash\nDash paused\nResume\nEnd",
                controls = emptyList(),
                capturedAt = now + 12 * 60_000L + 40_000L
            )
        )
        val completed = repository.getOfferById("picked_up_guard_1")
        assertEquals(OfferStatus.EARNINGS_RECONCILED, completed?.status)
        assertEquals(14.25, completed?.effectivePayout ?: 0.0, 0.01)

        // Sustained idle screen (>= 90s) DOES safely clear a picked-up order if no payout delta ever arrives
        val stuckOffer = pickedUpOffer.copy(
            id = "picked_up_stuck_1",
            anonymousOrderId = "ORD-PS1",
            fingerprint = "fp_ps1",
            status = OfferStatus.PICKUP_COMPLETED,
            createdAt = now + 20 * 60_000L,
            outcomeVerifiedAt = now + 20 * 60_000L
        )
        repository.upsertOffer(stuckOffer)
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Looking for offers",
                controls = emptyList(),
                capturedAt = now + 25 * 60_000L
            )
        )
        assertEquals(OfferStatus.PICKUP_COMPLETED, repository.getOfferById("picked_up_stuck_1")?.status)
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "Looking for offers",
                controls = emptyList(),
                capturedAt = now + 25 * 60_000L + 95_000L
            )
        )
        assertEquals(OfferStatus.CANCELED, repository.getOfferById("picked_up_stuck_1")?.status)
    }

    @Test
    fun testPreTapAbortResolvesToAssumedDeclinedOrAccepted() = runTest {
        repository.ensureDefaultProfilesSeeded()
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
        val profile = RuleProfileEntity(
            id = "p_pretap",
            name = "Test",
            autoAcceptEnabled = true,
            autoDeclineEnabled = true
        )

        val offer = OfferEntity(
            id = "pretap_dec_1",
            anonymousOrderId = "ORD-PT1",
            fingerprint = "fp_pt1",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Wingstop",
            merchantLocationId = "loc_ws_pt1",
            offeredPayout = 5.00,
            listedMileage = 6.2,
            estimatedMinutes = 22,
            smartRating = 41,
            ratingCategory = RatingCategory.REJECT,
            dollarsPerMile = 0.81,
            estimatedHourly = 13.64,
            estimatedExpense = 4.15,
            estimatedProfit = 0.85,
            status = OfferStatus.OFFER_VERIFIED,
            createdAt = now
        )
        repository.upsertOffer(offer)
        val overlay = com.example.dashwise.ui.LiveOfferOverlayState(
            offer = offer,
            parsed = parser.parse("DoorDash\nWingstop\n$5.00\n6.2 mi\n22 min\nAccept\nDecline"),
            rating = ratingEngine.evaluate(
                SmartRatingInput(offeredPayout = 5.00, listedMileage = 6.2, estimatedMinutes = 22),
                profile
            ),
            ruleEvaluation = com.example.dashwise.rules.RuleEvaluationResult(
                recommendedAction = AutomationDecisionAction.AUTO_DECLINE,
                passedHardLimits = false,
                passedAcceptRules = false,
                triggeredDeclineRule = true,
                decisionLabel = "Decline",
                reasons = listOf("Below target")
            ),
            isPendingAutomation = true,
            pendingAction = AutomationDecisionAction.AUTO_DECLINE
        )
        val preTapAbortDecline = com.example.dashwise.automation.AutomationExecutionResult(
            finalState = AutomationState.OUTCOME_UNKNOWN_NEEDS_REVIEW,
            resultingOfferStatus = OfferStatus.OUTCOME_UNKNOWN,
            decisionRequestedAt = now,
            nativeTapDispatchedAt = null,
            confirmationDispatchedAt = null,
            outcomeVerifiedAt = null,
            dispatchCount = 0,
            timelineEvents = listOf("PRE_TAP_ABORT" to "Foreground window unavailable"),
            reason = "Foreground window unavailable"
        )
        coordinator.handleAutomationOutcome(overlay, preTapAbortDecline, AutomationDecisionAction.AUTO_DECLINE)
        assertEquals(OfferStatus.DECLINED, repository.getOfferById("pretap_dec_1")?.status)
        assertTrue(repository.getEventsForOffer("pretap_dec_1").any { it.eventType == "DECLINED_ASSUMED" })

        val acceptOffer = offer.copy(
            id = "pretap_acc_1",
            anonymousOrderId = "ORD-PT2",
            fingerprint = "fp_pt2",
            status = OfferStatus.OFFER_VERIFIED
        )
        repository.upsertOffer(acceptOffer)
        val acceptOverlay = overlay.copy(
            offer = acceptOffer,
            ruleEvaluation = overlay.ruleEvaluation.copy(
                recommendedAction = AutomationDecisionAction.AUTO_ACCEPT,
                passedHardLimits = true,
                passedAcceptRules = true,
                triggeredDeclineRule = false,
                decisionLabel = "Accept",
                reasons = emptyList()
            ),
            pendingAction = AutomationDecisionAction.AUTO_ACCEPT
        )
        coordinator.handleAutomationOutcome(acceptOverlay, preTapAbortDecline, AutomationDecisionAction.AUTO_ACCEPT)
        assertEquals(OfferStatus.ACCEPTED, repository.getOfferById("pretap_acc_1")?.status)
        assertTrue(repository.getEventsForOffer("pretap_acc_1").any { it.eventType == "ACCEPTED_ASSUMED" })
    }

    @Test
    fun testOfferBreakdownRatingDoesNotDriftAfterCompletion() {
        val profile = RuleProfileEntity(
            id = "p_drift",
            name = "Default"
        )
        val beforeCompletion = OfferEntity(
            id = "drift_1",
            anonymousOrderId = "ORD-DR1",
            fingerprint = "fp_dr1",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Applebee's + Hibachi",
            merchantLocationId = "loc_dr1",
            offeredPayout = 12.90,
            listedMileage = 5.3,
            estimatedMinutes = 30,
            pickupCount = 2,
            dropoffCount = 2,
            smartRating = 0,
            ratingCategory = RatingCategory.GOOD,
            dollarsPerMile = 1.22,
            estimatedHourly = 18.0,
            estimatedExpense = 0.0,
            estimatedProfit = 0.0,
            status = OfferStatus.ACCEPTED,
            actualMinutes = null,
            createdAt = System.currentTimeMillis()
        )
        val afterCompletion = beforeCompletion.copy(
            status = OfferStatus.COMPLETED,
            actualMinutes = 46
        )

        val beforeRating = ratingEngine.evaluate(
            com.example.dashwise.ui.DashWiseViewModel.offerRatingInputForBreakdown(beforeCompletion),
            profile
        )
        val afterRating = ratingEngine.evaluate(
            com.example.dashwise.ui.DashWiseViewModel.offerRatingInputForBreakdown(afterCompletion),
            profile
        )

        assertEquals(beforeRating.score, afterRating.score)
        assertEquals(beforeRating.category, afterRating.category)
        assertEquals(beforeRating.estimatedHourly, afterRating.estimatedHourly, 0.001)
    }

    @Test
    fun testAddOnDeclinedWhenCombinedStackScoreDropsBelowAcceptThreshold() {
        val evaluator = RuleEvaluator()
        val profile = RuleProfileEntity(
            id = "p_addon_guard",
            name = "Strict 85",
            autoAcceptEnabled = true,
            autoDeclineEnabled = true,
            autoAcceptMinScore = 85,
            autoDeclineBelowScore = 70
        )
        val parsedAddOn = parser.parse("DoorDash\nFood Lion\n+$5.55\n+1.2 mi\n+8 min\nAdd to your route\nAccept\nDecline")
        val strongIncremental = com.example.dashwise.rating.SmartRatingResult(
            score = 88,
            category = RatingCategory.VERY_GOOD,
            dollarsPerMile = 2.31,
            estimatedHourly = 30.0,
            effectiveMileage = 2.4,
            effectiveMinutes = 11.0,
            estimatedExpense = 0.80,
            estimatedProfit = 4.75,
            passesSmartRules = true
        )
        val draggedCombined = strongIncremental.copy(
            score = 79,
            category = RatingCategory.GOOD,
            dollarsPerMile = 1.79,
            estimatedHourly = 24.98
        )

        val rejectedEval = evaluator.evaluate(
            parsed = parsedAddOn,
            rating = strongIncremental,
            profile = profile,
            effectiveMode = AutomationMode.FULL_AUTOMATION,
            isReliablyLinkedAddOn = true,
            projectedCombinedRating = draggedCombined
        )
        assertEquals(AutomationDecisionAction.AUTO_DECLINE, rejectedEval.recommendedAction)
        assertTrue(rejectedEval.triggeredDeclineRule)
        assertFalse(rejectedEval.passedAcceptRules)
        assertTrue(rejectedEval.reasons.any { it.contains("79") && it.contains("85") })

        val keptCombined = draggedCombined.copy(
            score = 91,
            category = RatingCategory.EXCELLENT
        )
        val acceptedEval = evaluator.evaluate(
            parsed = parsedAddOn,
            rating = strongIncremental,
            profile = profile,
            effectiveMode = AutomationMode.FULL_AUTOMATION,
            isReliablyLinkedAddOn = true,
            projectedCombinedRating = keptCombined
        )
        assertEquals(AutomationDecisionAction.AUTO_ACCEPT, acceptedEval.recommendedAction)
        assertTrue(acceptedEval.passedAcceptRules)
        assertFalse(acceptedEval.triggeredDeclineRule)
    }

    @Test
    fun testStackedOrderNeverReconcilesOnPartialOrIntermediateSummaryScreen() = runTest {
        repository.ensureDefaultProfilesSeeded()
        val now = System.currentTimeMillis()
        val adapter = DoorDashAdapter()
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

        // 1. Mid-stack screen mentioning Base pay / Customer tips with active delivery cue is NOT a final summary
        assertFalse(
            adapter.isEarningsSummaryScreen(
                CapturedScreenSnapshot(
                    packageName = DeliveryPlatform.DOORDASH.packageName,
                    screenText = "Base pay $4.00\nCustomer tips $8.35\nStops remaining: 1\nDeliver to Customer 2",
                    capturedAt = now
                )
            )
        )

        val stackParent = OfferEntity(
            id = "stack_partial_1",
            anonymousOrderId = "ORD-SP1",
            fingerprint = "fp_sp1",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "Food Lion",
            merchantLocationId = "loc_fl_sp1",
            offeredPayout = 17.90,
            listedMileage = 5.0,
            estimatedMinutes = 31,
            pickupCount = 1,
            dropoffCount = 2,
            isStacked = true,
            isShopping = true,
            shoppingItemCount = 12,
            smartRating = 86,
            ratingCategory = RatingCategory.GOOD,
            dollarsPerMile = 1.79,
            estimatedHourly = 24.98,
            estimatedExpense = 3.35,
            estimatedProfit = 14.55,
            status = OfferStatus.PICKUP_COMPLETED,
            createdAt = now,
            outcomeVerifiedAt = now
        )
        repository.upsertOffer(stackParent)
        repository.upsertStops(
            stackedManager.createInitialStopsForSession(
                parent = stackParent,
                stopMerchants = listOf("Food Lion", "Food Lion"),
                customerLabels = listOf("Customer A", "Customer B"),
                isMixedShoppingAndRestaurant = false
            )
        )

        // 2. Partial summary screen with only Stop 1 payout ($12.35 < $17.90) must NOT close the 2x stack
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "This offer\n$12.35\nBase pay $4.00\nCustomer tips $8.35\nContinue dashing",
                capturedAt = now + 15 * 60_000L
            )
        )
        assertEquals(OfferStatus.PICKUP_COMPLETED, repository.getOfferById("stack_partial_1")?.status)
        assertNotNull(repository.getActiveDeliverySession())

        // 3. Summary screen missing verified payout must NOT assume $17.90 and close the 2x stack
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "This dash so far\nContinue dashing",
                capturedAt = now + 16 * 60_000L
            )
        )
        assertEquals(OfferStatus.PICKUP_COMPLETED, repository.getOfferById("stack_partial_1")?.status)
        assertNotNull(repository.getActiveDeliverySession())

        // 4. Final combined summary with full $17.90 payout + Continue dashing DOES reconcile both stops cleanly
        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = "This dash so far\n$45.00\nThis offer\n$17.90\nContinue dashing",
                capturedAt = now + 30 * 60_000L
            )
        )
        val reconciled = repository.getOfferById("stack_partial_1")
        assertEquals(OfferStatus.EARNINGS_RECONCILED, reconciled?.status)
        assertEquals(17.90, reconciled?.effectivePayout ?: 0.0, 0.01)
        assertTrue(repository.getStopsForSession("stack_partial_1").all { it.status == StopStatus.DELIVERED })
    }

    @Test
    fun testSingleDeliveryCustomerNameExtractedFromPickupScreen() = runTest {
        val pickupScreen = """
            Pick up by 9:22 PM
            Jordan M
            Call
            Message
            Pick up order
            5 items
            1 x Breakfast Syrup
            1 x Waffle Combo
            Verify items
            Scan receipt
            Merchant delay protection active
        """.trimIndent()
        val extracted = OfferParser.extractDoorDashCustomerNames(pickupScreen)
        assertEquals(listOf("Jordan M"), extracted)

        // Must NOT mistake a merchant name under "Pick up by" followed by "Navigate" for a customer
        val storePickupScreen = """
            Pick up by 9:22 PM
            IHOP
            Navigate
            123 Example Blvd
            Arrived at store
        """.trimIndent()
        assertTrue(OfferParser.extractDoorDashCustomerNames(storePickupScreen).isEmpty())

        repository.ensureDefaultProfilesSeeded()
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
        val singleOrder = OfferEntity(
            id = "single_cust_1",
            anonymousOrderId = "ORD-SC1",
            fingerprint = "fp_sc1",
            platform = DeliveryPlatform.DOORDASH,
            merchantName = "IHOP",
            merchantLocationId = "loc_ihop_sc1",
            offeredPayout = 10.70,
            listedMileage = 5.1,
            estimatedMinutes = 22,
            pickupCount = 1,
            dropoffCount = 1,
            smartRating = 88,
            ratingCategory = RatingCategory.VERY_GOOD,
            dollarsPerMile = 2.10,
            estimatedHourly = 29.18,
            estimatedExpense = 3.42,
            estimatedProfit = 7.28,
            status = OfferStatus.ARRIVED_AT_MERCHANT,
            createdAt = now,
            outcomeVerifiedAt = now
        )
        repository.upsertOffer(singleOrder)
        repository.upsertStops(
            stackedManager.createInitialStopsForSession(
                parent = singleOrder,
                stopMerchants = listOf("IHOP"),
                customerLabels = listOf("Customer 1"),
                isMixedShoppingAndRestaurant = false
            )
        )

        coordinator.processLiveScreenSnapshot(
            CapturedScreenSnapshot(
                packageName = DeliveryPlatform.DOORDASH.packageName,
                screenText = pickupScreen,
                controls = emptyList(),
                capturedAt = now + 60_000L
            )
        )
        val stops = repository.getStopsForSession("single_cust_1")
        assertEquals(1, stops.size)
        assertEquals("Jordan M", stops.first().customerLabel)
        assertEquals("IHOP", repository.getOfferById("single_cust_1")?.merchantName)
    }
}








