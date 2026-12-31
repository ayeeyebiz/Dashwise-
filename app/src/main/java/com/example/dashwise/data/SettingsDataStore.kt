package com.example.dashwise.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.dashwise.model.AutomationMode
import com.example.dashwise.model.DashWiseSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dashWiseDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "dashwise_settings"
)

class SettingsDataStore(private val context: Context) {
    private object Keys {
        val AUTOMATION_MODE = stringPreferencesKey("automation_mode")
        val IS_PAUSED = booleanPreferencesKey("is_paused")
        val AUTO_DECLINE_CONFIRMATION = booleanPreferencesKey("auto_decline_confirmation")
        val AUTO_ACCEPTANCE_VERIFICATION = booleanPreferencesKey("auto_acceptance_verification")
        val DELIVERY_COMPLETION_TRACKING = booleanPreferencesKey("delivery_completion_tracking")
        val ADD_ON_RECOGNITION = booleanPreferencesKey("add_on_recognition")
        val OFFER_SOUNDS = booleanPreferencesKey("offer_sounds")
        val WARNING_SOUNDS = booleanPreferencesKey("warning_sounds")
        val SOUND_VOLUME = floatPreferencesKey("sound_volume")
        val DIAGNOSTIC_RECORDING = booleanPreferencesKey("diagnostic_recording")
        val DAI_OBSERVATION = booleanPreferencesKey("dai_observation")
        val DAI_ADAPTIVE_RATING = booleanPreferencesKey("dai_adaptive_rating")
        val DAI_PREDICTIVE = booleanPreferencesKey("dai_predictive")
        val DAILY_GOAL = doublePreferencesKey("daily_goal")
        val WEEKLY_GOAL = doublePreferencesKey("weekly_goal")
        val AUTO_PAUSE_DOORDASH_ON_UBER = booleanPreferencesKey("auto_pause_doordash_on_uber")
        val AUTO_STOP_UBER_ON_DOORDASH = booleanPreferencesKey("auto_stop_uber_on_doordash")
        val AUTO_PAUSE_OTHER_APPS_ON_SHIPT = booleanPreferencesKey("auto_pause_other_apps_on_shipt")
        val AUTO_RESUME_OTHER_APP = booleanPreferencesKey("auto_resume_other_app")
    }

    val settingsFlow: Flow<DashWiseSettings> = context.dashWiseDataStore.data.map { prefs ->
        val modeName = prefs[Keys.AUTOMATION_MODE] ?: AutomationMode.MONITORING_ONLY.name
        val mode = runCatching { AutomationMode.valueOf(modeName) }
            .getOrDefault(AutomationMode.MONITORING_ONLY)
        DashWiseSettings(
            automationMode = mode,
            isPaused = prefs[Keys.IS_PAUSED] ?: false,
            autoDeclineConfirmation = prefs[Keys.AUTO_DECLINE_CONFIRMATION] ?: true,
            autoAcceptanceVerification = prefs[Keys.AUTO_ACCEPTANCE_VERIFICATION] ?: true,
            deliveryCompletionTracking = prefs[Keys.DELIVERY_COMPLETION_TRACKING] ?: true,
            addOnRecognition = prefs[Keys.ADD_ON_RECOGNITION] ?: true,
            offerSoundsEnabled = prefs[Keys.OFFER_SOUNDS] ?: true,
            warningSoundsEnabled = prefs[Keys.WARNING_SOUNDS] ?: true,
            soundVolume = prefs[Keys.SOUND_VOLUME] ?: 0.8f,
            diagnosticRecordingEnabled = prefs[Keys.DIAGNOSTIC_RECORDING] ?: true,
            daiObservationEnabled = prefs[Keys.DAI_OBSERVATION] ?: true,
            daiAdaptiveRatingEnabled = prefs[Keys.DAI_ADAPTIVE_RATING] ?: false,
            daiPredictiveInsightsEnabled = prefs[Keys.DAI_PREDICTIVE] ?: true,
            dailyEarningsGoal = prefs[Keys.DAILY_GOAL] ?: 200.0,
            weeklyEarningsGoal = prefs[Keys.WEEKLY_GOAL] ?: 1000.0,
            autoPauseDoorDashOnUber = prefs[Keys.AUTO_PAUSE_DOORDASH_ON_UBER] ?: false,
            autoStopUberOnDoorDash = prefs[Keys.AUTO_STOP_UBER_ON_DOORDASH] ?: false,
            autoPauseOtherAppsOnShipt = prefs[Keys.AUTO_PAUSE_OTHER_APPS_ON_SHIPT] ?: true,
            autoResumeOtherAppAfterDelivery = prefs[Keys.AUTO_RESUME_OTHER_APP] ?: false
        )
    }

    suspend fun updateSettings(transform: (DashWiseSettings) -> DashWiseSettings) {
        context.dashWiseDataStore.edit { prefs ->
            val currentMode = prefs[Keys.AUTOMATION_MODE]?.let {
                runCatching { AutomationMode.valueOf(it) }.getOrNull()
            } ?: AutomationMode.MONITORING_ONLY
            val current = DashWiseSettings(
                automationMode = currentMode,
                isPaused = prefs[Keys.IS_PAUSED] ?: false,
                autoDeclineConfirmation = prefs[Keys.AUTO_DECLINE_CONFIRMATION] ?: true,
                autoAcceptanceVerification = prefs[Keys.AUTO_ACCEPTANCE_VERIFICATION] ?: true,
                deliveryCompletionTracking = prefs[Keys.DELIVERY_COMPLETION_TRACKING] ?: true,
                addOnRecognition = prefs[Keys.ADD_ON_RECOGNITION] ?: true,
                offerSoundsEnabled = prefs[Keys.OFFER_SOUNDS] ?: true,
                warningSoundsEnabled = prefs[Keys.WARNING_SOUNDS] ?: true,
                soundVolume = prefs[Keys.SOUND_VOLUME] ?: 0.8f,
                diagnosticRecordingEnabled = prefs[Keys.DIAGNOSTIC_RECORDING] ?: true,
                daiObservationEnabled = prefs[Keys.DAI_OBSERVATION] ?: true,
                daiAdaptiveRatingEnabled = prefs[Keys.DAI_ADAPTIVE_RATING] ?: false,
                daiPredictiveInsightsEnabled = prefs[Keys.DAI_PREDICTIVE] ?: true,
                dailyEarningsGoal = prefs[Keys.DAILY_GOAL] ?: 200.0,
                weeklyEarningsGoal = prefs[Keys.WEEKLY_GOAL] ?: 1000.0,
                autoPauseDoorDashOnUber = prefs[Keys.AUTO_PAUSE_DOORDASH_ON_UBER] ?: false,
                autoStopUberOnDoorDash = prefs[Keys.AUTO_STOP_UBER_ON_DOORDASH] ?: false,
                autoPauseOtherAppsOnShipt = prefs[Keys.AUTO_PAUSE_OTHER_APPS_ON_SHIPT] ?: true,
                autoResumeOtherAppAfterDelivery = prefs[Keys.AUTO_RESUME_OTHER_APP] ?: false
            )
            val updated = transform(current)
            prefs[Keys.AUTOMATION_MODE] = updated.automationMode.name
            prefs[Keys.IS_PAUSED] = updated.isPaused
            prefs[Keys.AUTO_DECLINE_CONFIRMATION] = updated.autoDeclineConfirmation
            prefs[Keys.AUTO_ACCEPTANCE_VERIFICATION] = updated.autoAcceptanceVerification
            prefs[Keys.DELIVERY_COMPLETION_TRACKING] = updated.deliveryCompletionTracking
            prefs[Keys.ADD_ON_RECOGNITION] = updated.addOnRecognition
            prefs[Keys.OFFER_SOUNDS] = updated.offerSoundsEnabled
            prefs[Keys.WARNING_SOUNDS] = updated.warningSoundsEnabled
            prefs[Keys.SOUND_VOLUME] = updated.soundVolume
            prefs[Keys.DIAGNOSTIC_RECORDING] = updated.diagnosticRecordingEnabled
            prefs[Keys.DAI_OBSERVATION] = updated.daiObservationEnabled
            prefs[Keys.DAI_ADAPTIVE_RATING] = updated.daiAdaptiveRatingEnabled
            prefs[Keys.DAI_PREDICTIVE] = updated.daiPredictiveInsightsEnabled
            prefs[Keys.DAILY_GOAL] = updated.dailyEarningsGoal
            prefs[Keys.WEEKLY_GOAL] = updated.weeklyEarningsGoal
            prefs[Keys.AUTO_PAUSE_DOORDASH_ON_UBER] = updated.autoPauseDoorDashOnUber
            prefs[Keys.AUTO_STOP_UBER_ON_DOORDASH] = updated.autoStopUberOnDoorDash
            prefs[Keys.AUTO_PAUSE_OTHER_APPS_ON_SHIPT] = updated.autoPauseOtherAppsOnShipt
            prefs[Keys.AUTO_RESUME_OTHER_APP] = updated.autoResumeOtherAppAfterDelivery
        }
    }
}
