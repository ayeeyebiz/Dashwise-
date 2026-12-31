package com.example.dashwise

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.example.dashwise.data.DashWiseRepository
import com.example.dashwise.data.db.DashWiseDatabase
import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.ui.screens.RulesScreen
import com.example.ui.theme.DashWiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h915dp-xxhdpi")
class RulesScreenInteractionTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var db: DashWiseDatabase
    private lateinit var repository: DashWiseRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = DashWiseDatabase.buildInMemory(context)
        repository = DashWiseRepository(db)
        runBlocking { repository.ensureDefaultProfilesSeeded() }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun mountRulesScreen(): () -> RuleProfileEntity {
        var profiles by mutableStateOf(runBlocking { repository.getAllProfilesSnapshot() })
        val getSelected: () -> RuleProfileEntity = {
            profiles.firstOrNull { it.isSelected } ?: profiles.first()
        }

        composeRule.setContent {
            DashWiseTheme {
                val selected = getSelected()
                RulesScreen(
                    profiles = profiles,
                    selectedProfile = selected,
                    onSelectProfile = { profileId ->
                        runBlocking {
                            repository.selectProfile(profileId)
                            profiles = repository.getAllProfilesSnapshot()
                        }
                    },
                    onSaveProfile = { updated ->
                        runBlocking {
                            repository.saveProfile(updated)
                            profiles = repository.getAllProfilesSnapshot()
                        }
                    },
                    onUpdateSelectedProfile = { transform ->
                        val next = transform(getSelected())
                        runBlocking {
                            repository.saveProfile(next)
                            profiles = repository.getAllProfilesSnapshot()
                        }
                    },
                    onRestoreDefaults = { target ->
                        runBlocking {
                            repository.saveProfile(DashWiseRepository.factoryDefaultsFor(target))
                            profiles = repository.getAllProfilesSnapshot()
                        }
                    },
                    onCreateProfile = { name ->
                        runBlocking {
                            val created = repository.createProfile(name, getSelected())
                            repository.selectProfile(created.id)
                            profiles = repository.getAllProfilesSnapshot()
                        }
                    },
                    onDuplicateProfile = { source ->
                        runBlocking {
                            val copy = repository.duplicateProfile(source)
                            repository.selectProfile(copy.id)
                            profiles = repository.getAllProfilesSnapshot()
                        }
                    },
                    onRenameProfile = { target, newName ->
                        runBlocking {
                            repository.saveProfile(target.copy(name = newName.trim()))
                            profiles = repository.getAllProfilesSnapshot()
                        }
                    },
                    onDeleteProfile = { target ->
                        runBlocking {
                            repository.deleteProfile(target)
                            profiles = repository.getAllProfilesSnapshot()
                        }
                    }
                )
            }
        }
        composeRule.waitForIdle()
        return getSelected
    }

    @Test
    fun weekdayAndWeekendProfilesCanBeSelectedAndRemainIndependent() {
        val getSelected = mountRulesScreen()

        // Starts with Weekday selected
        composeRule.onNodeWithTag("profile_chip_profile_weekday").assertIsSelected()
        composeRule.onNodeWithTag("profile_chip_profile_weekend").assertIsNotSelected()
        composeRule.onNodeWithText("Auto Accept (Weekday)").assertExists()

        // Switch to Weekend
        composeRule.onNodeWithTag("profile_chip_profile_weekend").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("profile_chip_profile_weekend").assertIsSelected()
        composeRule.onNodeWithTag("profile_chip_profile_weekday").assertIsNotSelected()
        composeRule.onNodeWithText("Auto Accept (Weekend)").assertExists()
        composeRule.onNodeWithText("Auto Decline (Weekend)").assertExists()

        // Enable Auto Accept on Weekend and bump score to 82
        composeRule.onNodeWithTag("switch_profile_auto_accept").performClick()
        composeRule.onNodeWithTag("btn_auto_accept_plus").performClick()
        composeRule.onNodeWithTag("btn_auto_accept_plus").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("switch_profile_auto_accept").assertIsOn()
        composeRule.onNodeWithText("82–100").assertExists()

        // Switch back to Weekday — Weekday must still be OFF at 80–100
        composeRule.onNodeWithTag("profile_chip_profile_weekday").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("profile_chip_profile_weekday").assertIsSelected()
        composeRule.onNodeWithTag("switch_profile_auto_accept").assertIsOff()
        composeRule.onNodeWithText("80–100").assertExists()

        // Switch back to Weekend — Weekend settings must still be ON at 82–100
        composeRule.onNodeWithTag("profile_chip_profile_weekend").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("switch_profile_auto_accept").assertIsOn()
        composeRule.onNodeWithText("82–100").assertExists()
        assertEquals("profile_weekend", getSelected().id)

        runBlocking {
            val all = repository.getAllProfilesSnapshot()
            val weekday = all.first { it.id == "profile_weekday" }
            val weekend = all.first { it.id == "profile_weekend" }
            assertFalse(weekday.isSelected)
            assertFalse(weekday.autoAcceptEnabled)
            assertEquals(80, weekday.autoAcceptMinScore)
            assertTrue(weekend.isSelected)
            assertTrue(weekend.autoAcceptEnabled)
            assertEquals(82, weekend.autoAcceptMinScore)
        }
    }

    @Test
    fun autoAcceptAndAutoDeclineSwitchesToggleOnAndOffCleanly() {
        mountRulesScreen()

        // Both start OFF
        composeRule.onNodeWithTag("switch_profile_auto_accept").assertIsOff()
        composeRule.onNodeWithTag("switch_profile_auto_decline").assertIsOff()

        // Turn Auto Accept ON
        composeRule.onNodeWithTag("switch_profile_auto_accept").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("switch_profile_auto_accept").assertIsOn()
        composeRule.onNodeWithTag("switch_profile_auto_decline").assertIsOff()

        // Turn Auto Decline ON
        composeRule.onNodeWithTag("switch_profile_auto_decline").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("switch_profile_auto_accept").assertIsOn()
        composeRule.onNodeWithTag("switch_profile_auto_decline").assertIsOn()

        // Turn Auto Accept OFF
        composeRule.onNodeWithTag("switch_profile_auto_accept").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("switch_profile_auto_accept").assertIsOff()
        composeRule.onNodeWithTag("switch_profile_auto_decline").assertIsOn()

        // Turn Auto Decline OFF
        composeRule.onNodeWithTag("switch_profile_auto_decline").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("switch_profile_auto_decline").assertIsOff()

        runBlocking {
            val persisted = repository.getSelectedProfileOrDefault()
            assertFalse(persisted.autoAcceptEnabled)
            assertFalse(persisted.autoDeclineEnabled)
        }
    }

    @Test
    fun acceptAndDeclineScoreSlidersAndSteppersUpdateSmoothlyAndPersist() {
        val getSelected = mountRulesScreen()

        // Slide Auto Accept minimum score to 88
        composeRule.onNodeWithTag("slider_auto_accept_score")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(88f) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("88–100").assertExists()

        // Slide Auto Decline below score to 64
        composeRule.onNodeWithTag("slider_auto_decline_score")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(64f) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("< 64").assertExists()
        composeRule.onNodeWithText("Review 64–87").assertExists()

        // Stepper buttons fine-adjust by 1 point
        composeRule.onNodeWithTag("btn_auto_accept_minus").performScrollTo().performClick()
        composeRule.onNodeWithTag("btn_auto_decline_plus").performScrollTo().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("87–100").assertExists()
        composeRule.onNodeWithText("< 65").assertExists()

        // Cross-bound safety: lowering Auto Accept to 72 and raising Auto Decline to 80 nudges Accept up to 80
        composeRule.onNodeWithTag("slider_auto_accept_score")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(72f) }
        composeRule.onNodeWithTag("slider_auto_decline_score")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(80f) }
        composeRule.waitForIdle()

        assertEquals(80, getSelected().autoDeclineBelowScore)
        assertEquals(80, getSelected().autoAcceptMinScore)

        runBlocking {
            val persisted = repository.getSelectedProfileOrDefault()
            assertEquals(80, persisted.autoAcceptMinScore)
            assertEquals(80, persisted.autoDeclineBelowScore)
        }
    }

    @Test
    fun allDeliveryAndAdvancedWeightSlidersSupportSteppersAndDirectNumericInput() {
        val getSelected = mountRulesScreen()

        // 1. Standard Delivery slider: use + button and then direct numeric entry
        composeRule.onNodeWithTag("btn_target_hourly_plus").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(20.5, getSelected().deliveryTargetHourly, 0.01)

        composeRule.onNodeWithTag("badge_target_hourly").performScrollTo()
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("badge_target_hourly").performClick()
        repeat(4) {
            composeRule.mainClock.advanceTimeByFrame()
            ShadowLooper.runUiThreadTasks()
        }
        composeRule.onNodeWithTag("slider_numeric_input_field").performTextReplacement("27.5")
        repeat(4) {
            composeRule.mainClock.advanceTimeByFrame()
            ShadowLooper.runUiThreadTasks()
        }
        composeRule.onNodeWithTag("btn_slider_numeric_apply").performClick()
        repeat(4) {
            composeRule.mainClock.advanceTimeByFrame()
            ShadowLooper.runUiThreadTasks()
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(27.5, getSelected().deliveryTargetHourly, 0.01)
        composeRule.onNodeWithText("$27.50/hr").assertExists()

        // 2. Advanced Custom Rating Balance weight slider: enable balance, click +, then type 50
        composeRule.onNodeWithTag("rules_screen_list")
            .performScrollToNode(hasTestTag("tab_filters_weights"))
        composeRule.onNodeWithTag("tab_filters_weights").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rules_screen_list")
            .performScrollToNode(hasTestTag("switch_custom_rating_balance"))
        composeRule.onNodeWithTag("switch_custom_rating_balance").performClick()
        composeRule.waitForIdle()

        val initialWeight = getSelected().deliveryWeightHourly
        composeRule.onNodeWithTag("rules_screen_list")
            .performScrollToNode(hasTestTag("btn_delivery_weight_hourly_plus"))
        composeRule.onNodeWithTag("btn_delivery_weight_hourly_plus").performClick()
        composeRule.waitForIdle()
        assertEquals(initialWeight + 1, getSelected().deliveryWeightHourly)

        composeRule.onNodeWithTag("rules_screen_list")
            .performScrollToNode(hasTestTag("badge_delivery_weight_hourly"))
        composeRule.waitForIdle()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("badge_delivery_weight_hourly").performClick()
        repeat(4) {
            composeRule.mainClock.advanceTimeByFrame()
            ShadowLooper.runUiThreadTasks()
        }
        composeRule.onNodeWithTag("slider_numeric_input_field").performTextReplacement("50")
        repeat(4) {
            composeRule.mainClock.advanceTimeByFrame()
            ShadowLooper.runUiThreadTasks()
        }
        composeRule.onNodeWithTag("btn_slider_numeric_apply").performClick()
        repeat(4) {
            composeRule.mainClock.advanceTimeByFrame()
            ShadowLooper.runUiThreadTasks()
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        val updated = getSelected()
        assertEquals(50, updated.deliveryWeightHourly)
        assertEquals(
            100,
            updated.deliveryWeightHourly + updated.deliveryWeightMileage +
                updated.deliveryWeightPayout + updated.deliveryWeightFuel
        )
    }
}

