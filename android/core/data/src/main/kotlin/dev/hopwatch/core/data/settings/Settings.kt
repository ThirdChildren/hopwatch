// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.settings

import android.content.Context
import android.content.SharedPreferences
import dev.hopwatch.core.data.retention.RetentionPolicy
import dev.hopwatch.core.engine.DnsUpstreamConfig
import dev.hopwatch.core.engine.DotPresets
import dev.hopwatch.core.engine.DotServer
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
    /** Where the fake DNS forwards the queries (ADR-051): DoT to Quad9 by default. */
    val dnsResolver: DnsResolver = DnsResolver.QUAD9,
    /** The saved custom resolver, kept when another one is chosen; null if none (or unreadable). */
    val customDot: DotServer? = null,
    /** DoT failures go in clear to the DNS servers of the network: off by default (ADR-051). */
    val dnsFallback: Boolean = false,
) {
    /**
     * The engine keys for these choices (finding 47: always explicit), or
     * null when [DnsResolver.CUSTOM] is chosen without a valid saved
     * resolver (only a damaged settings file): the VPN then runs without
     * interception, as when the settings cannot be read.
     */
    fun dnsUpstream(): DnsUpstreamConfig? =
        when (dnsResolver) {
            DnsResolver.NETWORK -> DnsUpstreamConfig.Network
            DnsResolver.CUSTOM -> customDot?.let { DnsUpstreamConfig.Dot(it, dnsFallback) }
            else -> DnsUpstreamConfig.Dot(checkNotNull(dnsResolver.preset), dnsFallback)
        }
}

/**
 * The resolver choices of Settings → DNS (ADR-051, docs/plans/M1.md §P7c).
 * [key] is what the settings file stores; [preset] the DoT resolver of a
 * preset.
 */
enum class DnsResolver(
    val key: String,
    val preset: DotServer?,
) {
    /** The default: filters malicious domains (answered as NXDOMAIN). */
    QUAD9("quad9", DotPresets.QUAD9),
    QUAD9_UNFILTERED("quad9_unfiltered", DotPresets.QUAD9_UNFILTERED),
    CLOUDFLARE("cloudflare", DotPresets.CLOUDFLARE),

    /** A TLS name and 1–4 IP literals typed by the user ([SettingsValues.customDot]). */
    CUSTOM("custom", null),

    /** In clear to the DNS servers of the Wi-Fi or mobile network (ADR-039): an explicit choice. */
    NETWORK("network", null),
    ;

    companion object {
        /** An unknown or missing key is the default: never a resolver the user did not pick, never clear text. */
        fun fromKey(key: String?): DnsResolver = entries.firstOrNull { it.key == key } ?: QUAD9

        /** The preset with this resolver, or null for a custom one. */
        fun presetOf(server: DotServer): DnsResolver? = entries.firstOrNull { it.preset == server }
    }
}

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

    fun getString(key: String): String?

    fun putString(
        key: String,
        value: String,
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
            dnsResolver = DnsResolver.fromKey(store.getString(KEY_DNS_RESOLVER)),
            customDot = readCustomDot(),
            dnsFallback = store.getBoolean(KEY_DNS_FALLBACK, false),
        )

    /**
     * The saved custom resolver if it is still valid ([DotServer.isValid]).
     * One value, `name|addr,addr`: name and addresses change together.
     */
    private fun readCustomDot(): DotServer? {
        val saved = store.getString(KEY_CUSTOM_DOT) ?: return null
        val name = saved.substringBefore(CUSTOM_SEPARATOR)
        val addrs = saved.substringAfter(CUSTOM_SEPARATOR, "").split(',').filter(String::isNotEmpty)
        return DotServer(name, addrs).takeIf { DotServer.isValid(it) }
    }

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

    /**
     * Chooses a resolver; the running VPN follows at once (`UpdateConfig`).
     * [DnsResolver.CUSTOM] is chosen only if a valid custom resolver is
     * saved (otherwise use [setCustomDot]); returns whether it was chosen.
     */
    suspend fun setDnsResolver(resolver: DnsResolver): Boolean =
        withContext(io) {
            if (resolver == DnsResolver.CUSTOM && readCustomDot() == null) return@withContext false
            store.putString(KEY_DNS_RESOLVER, resolver.key)
            true
        }

    /**
     * Saves a custom resolver (validated by [DotServer.parse]) and chooses
     * it. The resolver is written before the choice, in one value, so every
     * intermediate state read by [values] is a valid configuration.
     */
    suspend fun setCustomDot(server: DotServer): Boolean =
        withContext(io) {
            if (!DotServer.isValid(server)) return@withContext false
            store.putString(KEY_CUSTOM_DOT, server.name + CUSTOM_SEPARATOR + server.addrs.joinToString(","))
            store.putString(KEY_DNS_RESOLVER, DnsResolver.CUSTOM.key)
            true
        }

    suspend fun setDnsFallback(enabled: Boolean) = withContext(io) { store.putBoolean(KEY_DNS_FALLBACK, enabled) }

    companion object {
        const val FILE_NAME: String = "settings"
        internal const val KEY_RETENTION_DAYS = "retention_days"
        internal const val KEY_FOREGROUND_APPS = "foreground_apps"
        internal const val KEY_INTERCEPT_DNS = "intercept_dns"
        internal const val KEY_DNS_RESOLVER = "dns_resolver"
        internal const val KEY_CUSTOM_DOT = "dns_custom"
        private const val CUSTOM_SEPARATOR = '|'
        internal const val KEY_DNS_FALLBACK = "dns_fallback"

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

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(
        key: String,
        value: String,
    ) = prefs.edit().putString(key, value).apply()

    override fun observe(onChange: () -> Unit): () -> Unit {
        // SharedPreferences keeps listeners in a weak map: the strong reference lives in the returned function.
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChange() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
