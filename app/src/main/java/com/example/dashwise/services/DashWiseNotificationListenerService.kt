package com.example.dashwise.services

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.example.dashwise.DashWiseApplication
import com.example.dashwise.model.DeliveryPlatform

/**
 * Real Android NotificationListenerService listening exclusively to DoorDash, Uber Eats, and Shipt
 * to wake offer capture immediately and reconcile additional tip notifications.
 */
class DashWiseNotificationListenerService : NotificationListenerService() {

    private val coordinator: LiveAutomationCoordinator?
        get() = (application as? DashWiseApplication)?.container?.liveCoordinator

    override fun onListenerConnected() {
        super.onListenerConnected()
        coordinator?.onNotificationListenerConnected(true)
    }

    override fun onListenerDisconnected() {
        coordinator?.onNotificationListenerConnected(false)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        val platform = DeliveryPlatform.entries.firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }
            ?: return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return

        coordinator?.onPlatformNotificationReceived(
            platform = platform,
            notificationKey = "${sbn.key}_${sbn.postTime}",
            title = title,
            text = text
        )
    }
}
