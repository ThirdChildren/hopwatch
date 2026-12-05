// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.snapshot

import dev.hopwatch.core.data.settings.PreferenceStore

/**
 * The single "recording finished" notification of card 11, without a timer:
 * the ingestor calls [onFlush] after every flush (on its writer), and the
 * first flush after the planned end of the recording notifies once. The id
 * of the recording already notified is kept in [store], so a restart of the
 * process does not notify again. [onFlush] only reads memory: the recording
 * is loaded by [set] (process start, start or end of a recording).
 */
class RecordingDueWatcher(
    storeProvider: () -> PreferenceStore,
    private val notify: (name: String) -> Unit,
    /** Removes the notification when no recording is left to create (created, stopped, deleted). */
    private val cancel: () -> Unit = {},
) {
    // Opened on first use, off the main thread.
    private val store by lazy(storeProvider)

    private data class Due(
        val id: Long,
        val name: String,
        val endTs: Long,
    )

    @Volatile
    private var due: Due? = null

    /** The recording in progress (null: none), with its planned end. */
    fun set(
        id: Long?,
        name: String = "",
        endTs: Long = Long.MAX_VALUE,
    ) {
        due = if (id == null || store.getInt(KEY_NOTIFIED, NONE) == id.toInt()) null else Due(id, name, endTs)
        if (id == null) cancel()
    }

    /**
     * After "Delete all data": the ids start again from 1, so the id already
     * notified is forgotten (a new recording with the same id must notify).
     */
    fun reset() {
        due = null
        store.putInt(KEY_NOTIFIED, NONE)
        cancel()
    }

    /** At most one notification per recording; false when nothing was due. */
    fun onFlush(nowTs: Long): Boolean {
        val d = due ?: return false
        if (nowTs < d.endTs) return false
        synchronized(this) {
            if (due != d) return false
            due = null
        }
        if (store.getInt(KEY_NOTIFIED, NONE) == d.id.toInt()) return false
        store.putInt(KEY_NOTIFIED, d.id.toInt())
        notify(d.name)
        return true
    }

    companion object {
        /** SharedPreferences file of the snapshot feature (not a user setting). */
        const val FILE_NAME: String = "snapshot_state"
        internal const val KEY_NOTIFIED = "recording_end_notified_id"
        internal const val NONE = -1
    }
}
