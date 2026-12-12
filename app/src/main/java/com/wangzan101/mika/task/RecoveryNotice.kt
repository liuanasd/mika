package com.wangzan101.mika.task

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import com.wangzan101.mika.R
import com.wangzan101.mika.core.run.Delivery
import com.wangzan101.mika.core.run.SendOutcome
import com.wangzan101.mika.i18n.tr

/** Local-only, closed vocabulary. No payload, deep link, action or reply capability. */
internal enum class RecoveryNotice(val message: Int) {
    Ledger(R.string.recovery_ledger),
    Dispatch(R.string.recovery_dispatch),
    Multiple(R.string.recovery_multiple),
    Scheduled(R.string.trigger_interrupted_body),
    Preparing(R.string.recovery_preparing),
    Paused(R.string.recovery_paused),
    Delivery(R.string.recovery_delivery),
    StoppedPlugin(R.string.recovery_stopped_plugin),
    Unverified(R.string.recovery_unverified);

    fun post(context: Context, scheduled: Boolean): SendOutcome {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return SendOutcome.Failed
        TaskService.ensureChannels(context)
        val channel = TaskService.resultChannel(context, scheduled)
        if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE)
            return SendOutcome.Failed
        val text = tr(message)
        val notification = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Mika")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setLocalOnly(true)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setAllowSystemGeneratedContextualActions(false)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .apply { if (scheduled) applyScheduledQuietHours(context) }
            .build()
        // A generic interruption review may follow immediately. It must not
        // replace the independent warning that a stopped plugin had unknown effects.
        manager.notify(if (this == StoppedPlugin) "mika-plugin-stop-review" else "mika-interruption-review", 1, notification)
        return SendOutcome.Delivered // Submitted to Android, not proof anyone saw it.
    }

    companion object {
        fun channel(context: Context, scheduled: Boolean) = LocalChannel { _, delivery ->
            // Never let a persisted Delivery.text or its thread reach the notice.
            // Only the current run can attest plugin cleanup, never an old notice ID.
            val issue = entries.firstOrNull { it != StoppedPlugin && delivery is Delivery.Notice && it.name == delivery.id }
            issue?.post(context, scheduled) ?: SendOutcome.Failed
        }
    }
}
