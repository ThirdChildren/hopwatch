// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import dev.hopwatch.MainActivity
import dev.hopwatch.R
import dev.hopwatch.core.engine.EngineErrorCode

/**
 * Notifications of the VPN (docs/plans/M0.md, P6a): a low-importance, ongoing
 * status notification with a static text (no periodic update in M0, to save
 * battery) and an error notification when the engine stops the VPN.
 */
class VpnNotifications(
    private val context: Context,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun createChannels() {
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(
                    CHANNEL_STATUS,
                    context.getString(R.string.notification_channel_status),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.notification_channel_status_description)
                    setShowBadge(false)
                },
                NotificationChannel(
                    CHANNEL_ERRORS,
                    context.getString(R.string.notification_channel_errors),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = context.getString(R.string.notification_channel_errors_description)
                },
            ),
        )
    }

    /** The "Stop" action is left out with always-on VPN: it is turned off in Settings (ADR-038). */
    fun status(showStopAction: Boolean): Notification {
        val builder =
            Notification
                .Builder(context, CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_stat_hopwatch)
                .setContentTitle(context.getString(R.string.notification_status_title))
                .setContentText(context.getString(R.string.notification_status_text))
                .setContentIntent(openAppIntent())
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
        if (showStopAction) {
            val stop =
                PendingIntent.getService(
                    context,
                    REQUEST_STOP,
                    Intent(context, HopVpnService::class.java).setAction(HopVpnService.ACTION_STOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            builder.addAction(
                Notification.Action
                    .Builder(
                        Icon.createWithResource(context, R.drawable.ic_stat_hopwatch),
                        context.getString(R.string.notification_action_stop),
                        stop,
                    ).build(),
            )
        }
        return builder.build()
    }

    fun showStatus(showStopAction: Boolean) {
        manager.notify(ID_STATUS, status(showStopAction))
    }

    /** Tells the user that the VPN was closed by an engine failure. No IP, domain or app name in the text. */
    fun showEngineFailure(code: EngineErrorCode) {
        val text =
            when (code) {
                EngineErrorCode.TUN_READ, EngineErrorCode.TUN_WRITE -> R.string.notification_error_tun
                else -> R.string.notification_error_engine
            }
        showError(text)
    }

    /** The system started the VPN (always-on) and it gave up before the engine: see [startFailureText]. */
    fun showStartFailure(
        reason: VpnError,
        fromApp: Boolean,
    ) {
        startFailureText(reason, fromApp)?.let(::showError)
    }

    private fun showError(text: Int) {
        val notification =
            Notification
                .Builder(context, CHANNEL_ERRORS)
                .setSmallIcon(R.drawable.ic_stat_hopwatch)
                .setContentTitle(context.getString(R.string.notification_error_title))
                .setContentText(context.getString(text))
                .setStyle(Notification.BigTextStyle().bigText(context.getString(text)))
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ERROR)
                .build()
        manager.notify(ID_ERROR, notification)
    }

    fun cancelError() {
        manager.cancel(ID_ERROR)
    }

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            context,
            REQUEST_OPEN,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    companion object {
        /**
         * Text of the error notification for a start that failed before the
         * engine, or null when the app asked for the start: the Home shows the
         * error. Started by the system (always-on, maybe with lockdown) nobody
         * looks at the Home, and the phone may be left without network.
         */
        fun startFailureText(
            reason: VpnError,
            fromApp: Boolean,
        ): Int? =
            when {
                fromApp -> null
                reason == VpnError.NETWORK_PERMISSION_DENIED -> R.string.vpn_error_network_permission
                reason == VpnError.CONSENT_MISSING -> R.string.vpn_error_consent
                else -> R.string.notification_error_engine
            }

        const val ID_STATUS = 1
        private const val ID_ERROR = 2
        private const val CHANNEL_STATUS = "vpn_status"
        private const val CHANNEL_ERRORS = "vpn_errors"
        private const val REQUEST_OPEN = 1
        private const val REQUEST_STOP = 2
    }
}
