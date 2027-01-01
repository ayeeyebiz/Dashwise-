package com.example.dashwise.services

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.example.dashwise.DashWiseApplication
import com.example.dashwise.diagnostics.OfferPipelineLogger
import com.example.dashwise.diagnostics.OfferPipelineStage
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
        val platform = DeliveryPlatform.fromPackage(pkg)
            ?.takeIf { it.supportsLiveCapture }
            ?: return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val standardText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val text = listOf(bigText.ifBlank { standardText }, subText)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("\n")
        if (title.isBlank() && text.isBlank()) {
            OfferPipelineLogger.shared.logFailure(
                stage = OfferPipelineStage.EVENT,
                reason = "Notification had blank title and text",
                platform = platform
            )
            return
        }

        OfferPipelineLogger.shared.logStage(
            stage = OfferPipelineStage.EVENT,
            outcome = "NOTIFICATION_RECEIVED",
            platform = platform,
            rawSnippet = "$title\n$text"
        )

        coordinator?.onPlatformNotificationReceived(
            platform = platform,
            notificationKey = "${sbn.key}_${sbn.postTime}",
            title = title,
            text = text
        )
    }
}
