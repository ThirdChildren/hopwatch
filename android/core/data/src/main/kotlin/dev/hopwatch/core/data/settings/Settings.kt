// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.settings

import android.content.Context
import android.content.SharedPreferences
import dev.hopwatch.core.data.retention.RetentionPolicy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/** The user's choices (docs/plans/M1.md §P8b). Defaults: privacy first (CLAUDE.md, rule 3). */
data class SettingsValues(
    /** Days of raw flows and DNS queries kept, [RetentionPolicy.MIN_DAYS]..[RetentionPolicy.MAX_DAYS]. */
    val retentionDays: Int = RetentionPolicy.DEFAULT_DAYS,
    /** `flows.appForeground` from "Usage access" (ADR-045): off by default. */
    val foregroundAppsEnabled: Boolean = false,
    /** Fake DNS in the TUN (ADR-039), used by the VPN from P7b: on by default. */
    val interceptDns: Boolean = true,
)

/** Key-value storage behind [Settings]; [SharedPreferencesStore] in the app, a map in the tests. */
interface PreferenceStore {
    fun getInt(
        key: String,
        default: Int,
    ): Int

    fun getBoolean(
        key: String,
        default: Boolean,
    ): Boolean

    fun putInt(
        key: String,
        value: Int,
    )

    fun putBoolean(
        key: String,
        value: Boolean,
    )

    /** Calls [onChange] after every write; returns the function that unregisters it. */
    fun observe(onChange: () -> Unit): () -> Unit
}

/**
 * The settings, in the app's private storage (excluded from backup and
 * device transfer like everything else). Reads touch the disk the first
 * time: [current] is for background threads (the ingestor's writer, the VPN
 * start on IO); the UI uses [values] and the setters, which run on [io].
 */
class Settings(
    storeProvider: () -> PreferenceStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val store by lazy(storeProvider)

    /** Blocking: never on the main thread. */
    fun current(): SettingsValues =
        SettingsValues(
            retentionDays =
                RetentionPolicy.coerceDays(
                    store.getInt(KEY_RETENTION_DAYS, RetentionPolicy.DEFAULT_DAYS),
                ),
            foregroundAppsEnabled = store.getBoolean(KEY_FOREGROUND_APPS, false),
            interceptDns = store.getBoolean(KEY_INTERCEPT_DNS, true),
        )

    suspend fun load(): SettingsValues = withContext(io) { current() }

    /** The current values, then every change. */
    val values: Flow<SettingsValues> =
        callbackFlow {
            trySend(current())
            val unregister = store.observe { trySend(current()) }
            awaitClose(unregister)
        }.conflate()
            .distinctUntilChanged()
            .flowOn(io)

    /** Clamped to [RetentionPolicy.MIN_DAYS]..[RetentionPolicy.MAX_DAYS]. */
    suspend fun setRetentionDays(days: Int) =
        withContext(io) { store.putInt(KEY_RETENTION_DAYS, RetentionPolicy.coerceDays(days)) }

    suspend fun setForegroundAppsEnabled(enabled: Boolean) =
        withContext(io) { store.putBoolean(KEY_FOREGROUND_APPS, enabled) }

    suspend fun setInterceptDns(enabled: Boolean) = withContext(io) { store.putBoolean(KEY_INTERCEPT_DNS, enabled) }

    companion object {
        const val FILE_NAME: String = "settings"
        internal const val KEY_RETENTION_DAYS = "retention_days"
        internal const val KEY_FOREGROUND_APPS = "foreground_apps"
        internal const val KEY_INTERCEPT_DNS = "intercept_dns"

        /** On the app's `SharedPreferences` file [FILE_NAME], opened on first use. */
        fun of(context: Context): Settings {
            val app = context.applicationContext
            return Settings({ SharedPreferencesStore(app.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)) })
        }
    }
}

/** [PreferenceStore] on `SharedPreferences`; writes are `apply()` (in memory at once, on disk later). */
class SharedPreferencesStore(
    private val prefs: SharedPreferences,
) : PreferenceStore {
    override fun getInt(
        key: String,
        default: Int,
    ): Int = prefs.getInt(key, default)

    override fun getBoolean(
        key: String,
        default: Boolean,
    ): Boolean = prefs.getBoolean(key, default)

    override fun putInt(
        key: String,
        value: Int,
    ) = prefs.edit().putInt(key, value).apply()

    override fun putBoolean(
        key: String,
        value: Boolean,
    ) = prefs.edit().putBoolean(key, value).apply()

    override fun observe(onChange: () -> Unit): () -> Unit {
        // SharedPreferences keeps listeners in a weak map: the strong reference lives in the returned function.
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChange() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
