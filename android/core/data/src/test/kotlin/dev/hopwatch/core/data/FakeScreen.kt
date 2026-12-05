// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data

import dev.hopwatch.core.data.context.ScreenTimeline

/** A screen without history: the same state now and at any time. */
class FakeScreen(
    private val state: () -> Boolean,
) : ScreenTimeline {
    constructor(on: Boolean) : this({ on })

    override val isOn: Boolean get() = state()

    override fun isOnAt(ts: Long): Boolean = state()
}
