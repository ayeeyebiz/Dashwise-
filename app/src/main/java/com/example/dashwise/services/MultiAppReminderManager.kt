package com.example.dashwise.services

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.R
import com.example.dashwise.model.DeliveryPlatform
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Context.multiAppReminderDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "dashwise_multi_app_reminders"
)

/**
 * Persisted reminder tracking state for the currently active delivery session.
 * Survives app restarts so a resume reminder is still sent when the delivery finishes.
 */
data class MultiAppReminderState(
    val sessionId: String,
    val activePlatform: DeliveryPlatform,
    val companionPlatform: DeliveryPlatform,
    val pausePromptSent: Boolean = false,
    val driverConfirmedPaused: Boolean = false,
    val resumePromptSent: Boolean = false
)

interface MultiAppReminderStore {
    suspend fun read(): MultiAppReminderState?
    suspend fun write(state: MultiAppReminderState?)
}

class DataStoreMultiAppReminderStore(
    private val context: Context
) : MultiAppReminderStore {
    private object Keys {
        val SESSION_ID = stringPreferencesKey("session_id")
        val ACTIVE_PLATFORM = stringPreferencesKey("active_platform")
        val COMPANION_PLATFORM = stringPreferencesKey("companion_platform")
        val PAUSE_PROMPT_SENT = booleanPreferencesKey("pause_prompt_sent")
        val DRIVER_CONFIRMED_PAUSED = booleanPreferencesKey("driver_confirmed_paused")
        val RESUME_PROMPT_SENT = booleanPreferencesKey("resume_prompt_sent")
    }

    override suspend fun read(): MultiAppReminderState? {
        val prefs = context.multiAppReminderDataStore.data.first()
        val sessionId = prefs[Keys.SESSION_ID]?.takeIf { it.isNotBlank() } ?: return null
        val activeName = prefs[Keys.ACTIVE_PLATFORM] ?: return null
        val companionName = prefs[Keys.COMPANION_PLATFORM] ?: return null
        val active = runCatching { DeliveryPlatform.valueOf(activeName) }.getOrNull() ?: return null
        val companion = runCatching { DeliveryPlatform.valueOf(companionName) }.getOrNull() ?: return null
        return MultiAppReminderState(
            sessionId = sessionId,
            activePlatform = active,
            companionPlatform = companion,
            pausePromptSent = prefs[Keys.PAUSE_PROMPT_SENT] ?: false,
            driverConfirmedPaused = prefs[Keys.DRIVER_CONFIRMED_PAUSED] ?: false,
            resumePromptSent = prefs[Keys.RESUME_PROMPT_SENT] ?: false
        )
    }

    override suspend fun write(state: MultiAppReminderState?) {
        context.multiAppReminderDataStore.edit { prefs ->
            if (state == null) {
                prefs.clear()
            } else {
                prefs[Keys.SESSION_ID] = state.sessionId
                prefs[Keys.ACTIVE_PLATFORM] = state.activePlatform.name
                prefs[Keys.COMPANION_PLATFORM] = state.companionPlatform.name
                prefs[Keys.PAUSE_PROMPT_SENT] = state.pausePromptSent
                prefs[Keys.DRIVER_CONFIRMED_PAUSED] = state.driverConfirmedPaused
                prefs[Keys.RESUME_PROMPT_SENT] = state.resumePromptSent
            }
        }
    }
}

interface ReminderNotificationPoster {
    fun postPauseReminder(state: MultiAppReminderState)
    fun cancelPauseReminder()
    fun postResumeReminder(state: MultiAppReminderState, wasCanceled: Boolean)
}

/**
 * Posts standard Android notifications with a launch-only button to open the companion app.
 * Never taps, swipes, or presses anything inside DoorDash, Uber, or Shipt.
 */
class AndroidReminderNotificationPoster(
    private val context: Context
) : ReminderNotificationPoster {

    private val notificationManager: NotificationManagerCompat = NotificationManagerCompat.from(context)

    init {
        ensureChannel()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Multi-App Reminders",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Reminders to pause or resume DoorDash and Uber Driver manually"
            }
            val systemManager = context.getSystemService(NotificationManager::class.java)
            systemManager?.createNotificationChannel(channel)
        }
    }

    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return notificationManager.areNotificationsEnabled()
    }

    private fun buildOpenAppPendingIntent(
        platform: DeliveryPlatform,
        requestCode: Int
    ): PendingIntent? {
        val pm = context.packageManager
        val launchIntent = MultiAppReminderManager.launchPackagesFor(platform)
            .firstNotNullOfOrNull { pkg -> runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull() }
            ?: return null
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return PendingIntent.getActivity(
            context,
            requestCode,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildReceiverPendingIntent(
        action: String,
        sessionId: String,
        requestCode: Int
    ): PendingIntent {
        val intent = Intent(context, MultiAppReminderReceiver::class.java).apply {
            this.action = action
            putExtra(MultiAppReminderReceiver.EXTRA_SESSION_ID, sessionId)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    override fun postPauseReminder(state: MultiAppReminderState) {
        if (!canPostNotifications()) return
        ensureChannel()
        val companionLabel = MultiAppReminderManager.displayLabelFor(state.companionPlatform)
        val activeLabel = MultiAppReminderManager.displayLabelFor(state.activePlatform)
        val openPendingIntent = buildOpenAppPendingIntent(state.companionPlatform, REQ_OPEN_PAUSE)
        val confirmIntent = buildReceiverPendingIntent(
            action = MultiAppReminderReceiver.ACTION_CONFIRM_PAUSED,
            sessionId = state.sessionId,
            requestCode = REQ_CONFIRM_PAUSED
        )
        val dismissIntent = buildReceiverPendingIntent(
            action = MultiAppReminderReceiver.ACTION_DISMISS_PAUSE,
            sessionId = state.sessionId,
            requestCode = REQ_DISMISS_PAUSE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Pause $companionLabel?")
            .setContentText("Accepted $activeLabel delivery. Tap I paused it so DashWise reminds you to resume.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setDeleteIntent(dismissIntent)

        if (openPendingIntent != null) {
            builder.addAction(0, "Open $companionLabel", openPendingIntent)
        }
        builder.addAction(0, "I paused it", confirmIntent)
        builder.addAction(0, "Dismiss", dismissIntent)

        runCatching { notificationManager.notify(PAUSE_NOTIFICATION_ID, builder.build()) }
    }

    override fun cancelPauseReminder() {
        runCatching { notificationManager.cancel(PAUSE_NOTIFICATION_ID) }
    }

    override fun postResumeReminder(state: MultiAppReminderState, wasCanceled: Boolean) {
        if (!canPostNotifications()) return
        ensureChannel()
        val companionLabel = MultiAppReminderManager.displayLabelFor(state.companionPlatform)
        val activeLabel = MultiAppReminderManager.displayLabelFor(state.activePlatform)
        val openPendingIntent = buildOpenAppPendingIntent(state.companionPlatform, REQ_OPEN_RESUME)
        val outcomeWord = if (wasCanceled) "canceled" else "completed"

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Resume $companionLabel?")
            .setContentText("Your $activeLabel delivery is $outcomeWord. Turn $companionLabel back on when ready.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)

        if (openPendingIntent != null) {
            builder.setContentIntent(openPendingIntent)
            builder.addAction(0, "Open $companionLabel", openPendingIntent)
        }

        runCatching { notificationManager.notify(RESUME_NOTIFICATION_ID, builder.build()) }
    }

    companion object {
        const val CHANNEL_ID = "dashwise_multi_app_reminders"
        const val PAUSE_NOTIFICATION_ID = 4101
        const val RESUME_NOTIFICATION_ID = 4102
        private const val REQ_OPEN_PAUSE = 4111
        private const val REQ_CONFIRM_PAUSED = 4112
        private const val REQ_DISMISS_PAUSE = 4113
        private const val REQ_OPEN_RESUME = 4114
    }
}

/**
 * Coordinates manual multi-app pause/resume reminder notifications between DoorDash and Uber Driver.
 *
 * Safety invariants:
 * - Never taps, swipes, or presses anything inside DoorDash, Uber, or Shipt.
 * - Never runs for Shipt.
 * - Never repeats reminders for stacked orders or add-ons within the same parent delivery session.
 * - Only sends a resume reminder if the driver explicitly confirmed "I paused it" for that session.
 * - Persists state across app restarts via [MultiAppReminderStore].
 */
class MultiAppReminderManager(
    private val store: MultiAppReminderStore,
    private val poster: ReminderNotificationPoster,
    private val isEnabled: suspend () -> Boolean = { true }
) {
    private val mutex = Mutex()

    suspend fun onDeliveryAccepted(
        sessionId: String,
        activePlatform: DeliveryPlatform,
        isAddOn: Boolean = false
    ): Boolean = mutex.withLock {
        if (!isEnabled()) return@withLock false
        if (isAddOn) return@withLock false
        val companion = companionPlatformFor(activePlatform) ?: return@withLock false

        val existing = store.read()
        if (existing != null && existing.sessionId == sessionId && existing.pausePromptSent) {
            return@withLock false
        }

        val state = MultiAppReminderState(
            sessionId = sessionId,
            activePlatform = activePlatform,
            companionPlatform = companion,
            pausePromptSent = true,
            driverConfirmedPaused = false,
            resumePromptSent = false
        )
        store.write(state)
        poster.postPauseReminder(state)
        true
    }

    suspend fun triggerManualPausePrompt(
        activePlatform: DeliveryPlatform,
        sessionId: String
    ): Boolean = mutex.withLock {
        val companion = companionPlatformFor(activePlatform) ?: return@withLock false
        val existing = store.read()
        val state = if (existing != null && existing.sessionId == sessionId) {
            existing.copy(pausePromptSent = true)
        } else {
            MultiAppReminderState(
                sessionId = sessionId,
                activePlatform = activePlatform,
                companionPlatform = companion,
                pausePromptSent = true,
                driverConfirmedPaused = false,
                resumePromptSent = false
            )
        }
        store.write(state)
        poster.postPauseReminder(state)
        true
    }

    suspend fun confirmPaused(sessionId: String? = null): Boolean = mutex.withLock {
        val existing = store.read() ?: return@withLock false
        if (sessionId != null && existing.sessionId != sessionId) return@withLock false
        val updated = existing.copy(driverConfirmedPaused = true)
        store.write(updated)
        poster.cancelPauseReminder()
        true
    }

    suspend fun dismissPausePrompt(sessionId: String? = null) = mutex.withLock {
        val existing = store.read()
        if (existing != null && (sessionId == null || existing.sessionId == sessionId)) {
            if (!existing.driverConfirmedPaused) {
                store.write(existing.copy(driverConfirmedPaused = false))
            }
        }
        poster.cancelPauseReminder()
    }

    suspend fun onDeliveryFinished(
        sessionId: String,
        canceled: Boolean
    ): Boolean = mutex.withLock {
        val existing = store.read() ?: return@withLock false
        if (existing.sessionId != sessionId) return@withLock false

        val shouldNotifyResume = existing.driverConfirmedPaused && !existing.resumePromptSent && isEnabled()
        poster.cancelPauseReminder()
        store.write(null)

        if (shouldNotifyResume) {
            poster.postResumeReminder(existing.copy(resumePromptSent = true), wasCanceled = canceled)
            return@withLock true
        }
        false
    }

    suspend fun currentState(): MultiAppReminderState? = mutex.withLock { store.read() }

    companion object {
        fun companionPlatformFor(activePlatform: DeliveryPlatform): DeliveryPlatform? = when (activePlatform) {
            DeliveryPlatform.DOORDASH -> DeliveryPlatform.UBER_EATS
            DeliveryPlatform.UBER_EATS -> DeliveryPlatform.DOORDASH
            DeliveryPlatform.SHIPT -> null
        }

        fun displayLabelFor(platform: DeliveryPlatform): String = when (platform) {
            DeliveryPlatform.DOORDASH -> "DoorDash"
            DeliveryPlatform.UBER_EATS -> "Uber Driver"
            DeliveryPlatform.SHIPT -> "Shipt"
        }

        fun launchPackagesFor(platform: DeliveryPlatform): List<String> = when (platform) {
            DeliveryPlatform.DOORDASH -> listOf("com.doordash.driverapp", "com.dd.driver")
            DeliveryPlatform.UBER_EATS -> listOf(
                "com.ubercab.driver",
                "com.ubercab.driver.lite",
                "com.ubercab.uberlite"
            )
            DeliveryPlatform.SHIPT -> emptyList()
        }
    }
}
