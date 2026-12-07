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
 * status notification and an error notification when the engine stops the
 * VPN. The status text changes only when the DNS upstream changes state
 * ([StatusDns], docs/plans/M1.md §P7c), never periodically (battery).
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

    /**
     * The "Stop" action is left out with always-on VPN: it is turned off in
     * Settings (ADR-038). [dns] picks the text; no resolver name or address
     * (the notification is visible on the lock screen).
     */
    fun status(
        showStopAction: Boolean,
        dns: StatusDns = StatusDns.NORMAL,
    ): Notification {
        val text = context.getString(statusText(dns))
        val builder =
            Notification
                .Builder(context, CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_stat_hopwatch)
                .setContentTitle(context.getString(R.string.notification_status_title))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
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

    fun showStatus(
        showStopAction: Boolean,
        dns: StatusDns = StatusDns.NORMAL,
    ) {
        manager.notify(ID_STATUS, status(showStopAction, dns))
    }

    /**
     * Private DNS "hostname" set in Android does not apply inside the VPN
     * (`StrictNotApplied`, finding 69): the user's explicit choice is
     * replaced by HopWatch's upstream. Shown once per session, on the error
     * channel, without the resolver's name. [dot]: HopWatch forwards over
     * DoT (otherwise in clear to the network's DNS servers).
     */
    fun showPrivateDnsNotApplied(dot: Boolean) {
        val res =
            if (dot) {
                R.string.notification_private_dns_not_applied_dot
            } else {
                R.string.notification_private_dns_not_applied_network
            }
        val text = context.getString(res)
        val notification =
            Notification
                .Builder(context, CHANNEL_ERRORS)
                .setSmallIcon(R.drawable.ic_stat_hopwatch)
                .setContentTitle(context.getString(R.string.notification_private_dns_title))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .build()
        manager.notify(ID_PRIVATE_DNS, notification)
    }

    /**
     * The saved custom resolver no longer validates: this session runs
     * without interception, so the names leave as without HopWatch instead
     * of over DoT (privacy review of P7c). Once per session, on the error
     * channel, without the resolver's name.
     */
    fun showCustomDotInvalid() {
        val text = context.getString(R.string.notification_custom_dot_invalid_text)
        val notification =
            Notification
                .Builder(context, CHANNEL_ERRORS)
                .setSmallIcon(R.drawable.ic_stat_hopwatch)
                .setContentTitle(context.getString(R.string.notification_custom_dot_invalid_title))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(openAppIntent())
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .build()
        manager.notify(ID_CUSTOM_DOT, notification)
    }

    /** The DNS notices of a session ([showPrivateDnsNotApplied], [showCustomDotInvalid]). */
    fun cancelDnsNotices() {
        manager.cancel(ID_PRIVATE_DNS)
        manager.cancel(ID_CUSTOM_DOT)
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
        /** Text of the status notification for [dns]. */
        fun statusText(dns: StatusDns): Int =
            when (dns) {
                StatusDns.NORMAL -> R.string.notification_status_text
                StatusDns.DOT_FAILING -> R.string.notification_status_dot_failing
                StatusDns.FALLBACK_IN_USE -> R.string.notification_status_dot_fallback
                StatusDns.DOT_REFUSING -> R.string.notification_status_dot_refusing
            }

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
        private const val ID_PRIVATE_DNS = 3
        private const val ID_CUSTOM_DOT = 4
        private const val CHANNEL_STATUS = "vpn_status"
        private const val CHANNEL_ERRORS = "vpn_errors"
        private const val REQUEST_OPEN = 1
        private const val REQUEST_STOP = 2
    }
}

/**
 * The variant of the status notification: it changes only when this value
 * changes (`idle` and `ok` of the DoT resolver are both [NORMAL]).
 */
enum class StatusDns {
    NORMAL,

    /** DoT fails without fallback: the apps do not resolve names. */
    DOT_FAILING,

    /** DoT fails and the fallback sends the names in clear. */
    FALLBACK_IN_USE,

    /** The resolver answers but refuses everything: the apps do not resolve names. */
    DOT_REFUSING,
    ;

    companion object {
        fun of(status: DnsUpstreamStatus?): StatusDns =
            when (status?.alert) {
                DnsUpstreamAlert.FAILING -> DOT_FAILING
                DnsUpstreamAlert.FALLBACK_IN_USE -> FALLBACK_IN_USE
                DnsUpstreamAlert.REFUSING -> DOT_REFUSING
                null -> NORMAL
            }
    }
}
