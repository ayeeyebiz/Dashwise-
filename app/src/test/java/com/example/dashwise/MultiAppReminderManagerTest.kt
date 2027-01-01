package com.example.dashwise

import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.services.MultiAppReminderManager
import com.example.dashwise.services.MultiAppReminderState
import com.example.dashwise.services.MultiAppReminderStore
import com.example.dashwise.services.ReminderNotificationPoster
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiAppReminderManagerTest {

    private class FakeReminderStore : MultiAppReminderStore {
        var persisted: MultiAppReminderState? = null
        override suspend fun read(): MultiAppReminderState? = persisted
        override suspend fun write(state: MultiAppReminderState?) {
            persisted = state
        }
    }

    private class FakeNotificationPoster : ReminderNotificationPoster {
        val pausePrompts = mutableListOf<MultiAppReminderState>()
        var pauseCancels = 0
        val resumePrompts = mutableListOf<Pair<MultiAppReminderState, Boolean>>()

        override fun postPauseReminder(state: MultiAppReminderState) {
            pausePrompts.add(state)
        }

        override fun cancelPauseReminder() {
            pauseCancels++
        }

        override fun postResumeReminder(state: MultiAppReminderState, wasCanceled: Boolean) {
            resumePrompts.add(state to wasCanceled)
        }
    }

    @Test
    fun doorDashAccept_postsPauseUberReminderOnce() = runTest {
        val store = FakeReminderStore()
        val poster = FakeNotificationPoster()
        val manager = MultiAppReminderManager(store, poster)

        val first = manager.onDeliveryAccepted("sess_1", DeliveryPlatform.DOORDASH)
        val duplicate = manager.onDeliveryAccepted("sess_1", DeliveryPlatform.DOORDASH)

        assertTrue(first)
        assertFalse(duplicate)
        assertEquals(1, poster.pausePrompts.size)
        assertEquals(DeliveryPlatform.DOORDASH, poster.pausePrompts[0].activePlatform)
        assertEquals(DeliveryPlatform.UBER_EATS, poster.pausePrompts[0].companionPlatform)
        assertEquals("Uber Driver", MultiAppReminderManager.displayLabelFor(poster.pausePrompts[0].companionPlatform))
        assertTrue(poster.resumePrompts.isEmpty())
    }

    @Test
    fun uberAccept_postsPauseDoorDashReminderOnce() = runTest {
        val store = FakeReminderStore()
        val poster = FakeNotificationPoster()
        val manager = MultiAppReminderManager(store, poster)

        val posted = manager.onDeliveryAccepted("uber_1", DeliveryPlatform.UBER_EATS)

        assertTrue(posted)
        assertEquals(1, poster.pausePrompts.size)
        assertEquals(DeliveryPlatform.UBER_EATS, poster.pausePrompts[0].activePlatform)
        assertEquals(DeliveryPlatform.DOORDASH, poster.pausePrompts[0].companionPlatform)
        assertEquals("DoorDash", MultiAppReminderManager.displayLabelFor(poster.pausePrompts[0].companionPlatform))
    }

    @Test
    fun shiptAccept_neverPostsReminder() = runTest {
        val store = FakeReminderStore()
        val poster = FakeNotificationPoster()
        val manager = MultiAppReminderManager(store, poster)

        val posted = manager.onDeliveryAccepted("shipt_1", DeliveryPlatform.SHIPT)
        val manual = manager.triggerManualPausePrompt(DeliveryPlatform.SHIPT, "shipt_1")

        assertFalse(posted)
        assertFalse(manual)
        assertTrue(poster.pausePrompts.isEmpty())
        assertNull(store.persisted)
    }

    @Test
    fun finishWithoutConfirmingPaused_doesNotSendResumeReminder() = runTest {
        val store = FakeReminderStore()
        val poster = FakeNotificationPoster()
        val manager = MultiAppReminderManager(store, poster)

        manager.onDeliveryAccepted("sess_2", DeliveryPlatform.DOORDASH)
        val resumed = manager.onDeliveryFinished("sess_2", canceled = false)

        assertFalse(resumed)
        assertTrue(poster.resumePrompts.isEmpty())
        assertNull(store.persisted)
    }

    @Test
    fun dismissPausePrompt_doesNotSendResumeReminder() = runTest {
        val store = FakeReminderStore()
        val poster = FakeNotificationPoster()
        val manager = MultiAppReminderManager(store, poster)

        manager.onDeliveryAccepted("sess_3", DeliveryPlatform.DOORDASH)
        manager.dismissPausePrompt("sess_3")
        val resumed = manager.onDeliveryFinished("sess_3", canceled = false)

        assertEquals(2, poster.pauseCancels) // once on dismiss, once on finish
        assertFalse(resumed)
        assertTrue(poster.resumePrompts.isEmpty())
        assertNull(store.persisted)
    }

    @Test
    fun confirmPausedThenComplete_postsResumeReminderOnce() = runTest {
        val store = FakeReminderStore()
        val poster = FakeNotificationPoster()
        val manager = MultiAppReminderManager(store, poster)

        manager.onDeliveryAccepted("sess_4", DeliveryPlatform.DOORDASH)
        val confirmed = manager.confirmPaused("sess_4")
        val resumed = manager.onDeliveryFinished("sess_4", canceled = false)
        val secondFinish = manager.onDeliveryFinished("sess_4", canceled = false)

        assertTrue(confirmed)
        assertTrue(resumed)
        assertFalse(secondFinish)
        assertEquals(1, poster.resumePrompts.size)
        assertEquals(DeliveryPlatform.UBER_EATS, poster.resumePrompts[0].first.companionPlatform)
        assertFalse(poster.resumePrompts[0].second)
        assertNull(store.persisted)
    }

    @Test
    fun confirmPausedThenCancel_postsResumeReminderMarkedCanceled() = runTest {
        val store = FakeReminderStore()
        val poster = FakeNotificationPoster()
        val manager = MultiAppReminderManager(store, poster)

        manager.onDeliveryAccepted("sess_5", DeliveryPlatform.DOORDASH)
        manager.confirmPaused("sess_5")
        val resumed = manager.onDeliveryFinished("sess_5", canceled = true)

        assertTrue(resumed)
        assertEquals(1, poster.resumePrompts.size)
        assertTrue(poster.resumePrompts[0].second)
        assertEquals(DeliveryPlatform.UBER_EATS, poster.resumePrompts[0].first.companionPlatform)
        assertNull(store.persisted)
    }

    @Test
    fun stackedAndAddOnOrders_doNotRepeatPauseOrPrematurelyResume() = runTest {
        val store = FakeReminderStore()
        val poster = FakeNotificationPoster()
        val manager = MultiAppReminderManager(store, poster)

        // Parent stacked delivery accepted
        assertTrue(manager.onDeliveryAccepted("stack_1", DeliveryPlatform.DOORDASH, isAddOn = false))
        assertTrue(manager.confirmPaused("stack_1"))

        // Add-on arrives mid-delivery -> ignored, no duplicate pause prompt
        assertFalse(manager.onDeliveryAccepted("addon_1", DeliveryPlatform.DOORDASH, isAddOn = true))
        // Repeated acceptance callback for same stacked parent -> ignored
        assertFalse(manager.onDeliveryAccepted("stack_1", DeliveryPlatform.DOORDASH, isAddOn = false))
        // Unrelated stop/child id finishing -> ignored, no premature resume
        assertFalse(manager.onDeliveryFinished("addon_1", canceled = false))

        assertEquals(1, poster.pausePrompts.size)
        assertTrue(poster.resumePrompts.isEmpty())
        assertNotNull(store.persisted)

        // Final stop completes parent session -> now remind to resume once
        assertTrue(manager.onDeliveryFinished("stack_1", canceled = false))
        assertEquals(1, poster.resumePrompts.size)
    }

    @Test
    fun statePersistsAcrossAppRestart_andStillRemindsToResume() = runTest {
        val sharedStore = FakeReminderStore()
        val posterBeforeRestart = FakeNotificationPoster()
        val managerBeforeRestart = MultiAppReminderManager(sharedStore, posterBeforeRestart)

        managerBeforeRestart.onDeliveryAccepted("restart_1", DeliveryPlatform.DOORDASH)
        managerBeforeRestart.confirmPaused("restart_1")

        // Simulate process restart with a fresh manager and fresh poster sharing the persisted store
        val posterAfterRestart = FakeNotificationPoster()
        val managerAfterRestart = MultiAppReminderManager(sharedStore, posterAfterRestart)

        assertFalse(managerAfterRestart.onDeliveryAccepted("restart_1", DeliveryPlatform.DOORDASH))
        assertTrue(posterAfterRestart.pausePrompts.isEmpty())

        val resumed = managerAfterRestart.onDeliveryFinished("restart_1", canceled = false)
        assertTrue(resumed)
        assertEquals(1, posterAfterRestart.resumePrompts.size)
        assertEquals(DeliveryPlatform.UBER_EATS, posterAfterRestart.resumePrompts[0].first.companionPlatform)
        assertNull(sharedStore.persisted)
    }

    @Test
    fun remindersDisabled_suppressesAutoPrompts() = runTest {
        val store = FakeReminderStore()
        val poster = FakeNotificationPoster()
        val manager = MultiAppReminderManager(store, poster, isEnabled = { false })

        assertFalse(manager.onDeliveryAccepted("off_1", DeliveryPlatform.DOORDASH))
        assertTrue(poster.pausePrompts.isEmpty())
        assertNull(store.persisted)
    }

    @Test
    fun manualPauseReminder_andFinish_worksForConfirmedManualPause() = runTest {
        val store = FakeReminderStore()
        val poster = FakeNotificationPoster()
        val manager = MultiAppReminderManager(store, poster)

        assertTrue(manager.triggerManualPausePrompt(DeliveryPlatform.DOORDASH, "manual_1"))
        assertEquals(1, poster.pausePrompts.size)
        assertTrue(manager.confirmPaused("manual_1"))
        assertTrue(manager.onDeliveryFinished("manual_1", canceled = false))
        assertEquals(1, poster.resumePrompts.size)
    }

    @Test
    fun multiAppReminderManager_hasZeroAccessibilityOrTapDependencies() {
        val sourceFields = MultiAppReminderManager::class.java.declaredFields.map { it.type.name }
        assertTrue(sourceFields.none { it.contains("Accessibility", ignoreCase = true) })
        assertTrue(sourceFields.none { it.contains("CrossAppPause", ignoreCase = true) })
        assertTrue(sourceFields.none { it.contains("PlatformActionBridge", ignoreCase = true) })
        assertEquals(
            listOf("com.ubercab.driver", "com.ubercab.driver.lite", "com.ubercab.uberlite"),
            MultiAppReminderManager.launchPackagesFor(DeliveryPlatform.UBER_EATS)
        )
        assertEquals(
            listOf("com.doordash.driverapp", "com.dd.driver"),
            MultiAppReminderManager.launchPackagesFor(DeliveryPlatform.DOORDASH)
        )
        assertTrue(MultiAppReminderManager.launchPackagesFor(DeliveryPlatform.SHIPT).isEmpty())
    }
}
