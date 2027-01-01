package com.example.dashwise.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.dashwise.DashWiseApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles driver taps on "I paused it" and "Dismiss" notification actions.
 * Never performs any accessibility tap, swipe, or action inside other apps.
 */
class MultiAppReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        val app = context.applicationContext as? DashWiseApplication ?: return
        val manager = app.container.multiAppReminderManager
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.Default).launch {
            try {
                when (action) {
                    ACTION_CONFIRM_PAUSED -> manager.confirmPaused(sessionId)
                    ACTION_DISMISS_PAUSE -> manager.dismissPausePrompt(sessionId)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_CONFIRM_PAUSED = "com.example.dashwise.ACTION_REMINDER_CONFIRM_PAUSED"
        const val ACTION_DISMISS_PAUSE = "com.example.dashwise.ACTION_REMINDER_DISMISS_PAUSE"
        const val EXTRA_SESSION_ID = "extra_session_id"
    }
}
