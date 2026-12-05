// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.snapshot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context

/**
 * The one notification at the end of a reference recording (card 11): no
 * timer, posted by the first flush after the planned end
 * ([dev.hopwatch.core.data.snapshot.RecordingDueWatcher]). Without the
 * notification permission Android drops it, and the Reference screen still
 * says that the period is over.
 */
class SnapshotNotifications(
    private val context: Context,
    private val smallIcon: Int,
    private val openApp: () -> PendingIntent,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun showRecordingFinished(name: String) {
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                context.getString(R.string.snapshot_notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = context.getString(R.string.snapshot_notification_channel_description) },
        )
        val notification =
            Notification
                .Builder(context, CHANNEL)
                .setSmallIcon(smallIcon)
                .setContentTitle(context.getString(R.string.snapshot_notification_title))
                .setContentText(context.getString(R.string.snapshot_notification_text, name))
                .setContentIntent(openApp())
                .setAutoCancel(true)
                // The recording name stays off the lock screen.
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build()
        try {
            manager.notify(ID, notification)
        } catch (_: SecurityException) {
            // Notifications not allowed: the screen shows the end of the period anyway.
        }
    }

    /** No recording left to create: the notification would point to nothing. */
    fun cancel() {
        manager.cancel(ID)
    }

    private companion object {
        const val CHANNEL = "snapshot"
        const val ID = 3
    }
}
