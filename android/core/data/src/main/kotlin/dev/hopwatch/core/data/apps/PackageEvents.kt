// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.apps

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import dev.hopwatch.core.data.context.registerSystemReceiver

/**
 * Invalidates [AppResolver]'s cache when a package is added, replaced
 * (updated) or removed, so the next flow of that UID records the new label
 * and version. Dynamic receiver registered by the VPN service (the cache only
 * matters while flows arrive); the service also invalidates at every start,
 * to cover the changes made while it was off. Main thread only.
 */
class PackageEvents(
    private val context: Context,
    private val onChanged: () -> Unit,
) {
    private var registered = false

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                onChanged()
            }
        }

    fun start() {
        if (registered) return
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            }
        registerSystemReceiver(context, receiver, filter)
        registered = true
    }

    fun stop() {
        if (!registered) return
        context.unregisterReceiver(receiver)
        registered = false
    }
}
