// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import androidx.lifecycle.SavedStateHandle
import dev.hopwatch.core.data.repo.FlowListFilter
import dev.hopwatch.core.model.Flow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Time range of the History (docs/plans/M1.md §P9b): the list queries always have one. */
enum class TimeRange(
    val durationMs: Long?,
) {
    HOUR(60L * 60 * 1000),
    DAY(24L * 60 * 60 * 1000),
    WEEK(7L * 24 * 60 * 60 * 1000),

    /** Whole local days chosen by the user ([FilterSelection.customFromTs], [FilterSelection.customToTs]). */
    CUSTOM(null),
}

/** Protocol filter: all, TCP or UDP. */
enum class ProtoFilter(
    val proto: Int?,
) {
    ALL(null),
    TCP(Flow.PROTO_TCP),
    UDP(Flow.PROTO_UDP),
}

/**
 * The filters chosen by the user, saved in the `SavedStateHandle` (they
 * survive rotation and process death). [domain] is the text typed so far;
 * the queries use it 300 ms after the last key ([ConnectionsViewModel]).
 */
data class FilterSelection(
    val uid: Int? = null,
    /** Label of [uid] when it was chosen (the menu had it), so the chip needs no query. */
    val appLabel: String? = null,
    val countryCode: String? = null,
    val proto: ProtoFilter = ProtoFilter.ALL,
    val domain: String = "",
    val range: TimeRange = TimeRange.DAY,
    /** Start of the first local day of a [TimeRange.CUSTOM] range (ms, inclusive). */
    val customFromTs: Long? = null,
    /** Start of the day after the last local day of a [TimeRange.CUSTOM] range (ms, exclusive). */
    val customToTs: Long? = null,
    val includeFailed: Boolean = false,
) {
    /** Filters shared by the two tabs (the Live list ignores range and failed attempts). */
    fun listFilter(domain: String = this.domain): FlowListFilter =
        FlowListFilter(
            uid = uid,
            countryCode = countryCode,
            proto = proto.proto,
            nameContains = domain.trim().takeIf { it.isNotEmpty() },
        )

    /** The time window of the History at [now]: presets end in the future, so new flows show up. */
    fun window(now: Long): Pair<Long, Long> =
        when (val duration = range.durationMs) {
            null -> (customFromTs ?: (now - TimeRange.DAY.durationMs!!)) to (customToTs ?: Long.MAX_VALUE)
            else -> (now - duration) to Long.MAX_VALUE
        }

    /** True when the lists show less than the default (any filter set). */
    val narrowed: Boolean
        get() =
            uid != null || countryCode != null || proto != ProtoFilter.ALL || domain.isNotBlank() ||
                range != TimeRange.DAY || includeFailed

    internal fun saveTo(state: SavedStateHandle) {
        state[KEY_UID] = uid
        state[KEY_APP_LABEL] = appLabel
        state[KEY_CC] = countryCode
        state[KEY_PROTO] = proto.name
        state[KEY_DOMAIN] = domain
        state[KEY_RANGE] = range.name
        state[KEY_CUSTOM_FROM] = customFromTs
        state[KEY_CUSTOM_TO] = customToTs
        state[KEY_FAILED] = includeFailed
    }

    internal companion object {
        const val KEY_UID = "filter.uid"
        const val KEY_APP_LABEL = "filter.appLabel"
        const val KEY_CC = "filter.cc"
        const val KEY_PROTO = "filter.proto"
        const val KEY_DOMAIN = "filter.domain"
        const val KEY_RANGE = "filter.range"
        const val KEY_CUSTOM_FROM = "filter.customFrom"
        const val KEY_CUSTOM_TO = "filter.customTo"
        const val KEY_FAILED = "filter.failed"

        /** The saved selection; unknown or missing values fall back to the defaults. */
        fun restore(state: SavedStateHandle): FilterSelection {
            val range = state.get<String>(KEY_RANGE)?.let { name -> TimeRange.entries.firstOrNull { it.name == name } }
            val from = state.get<Long>(KEY_CUSTOM_FROM)
            val to = state.get<Long>(KEY_CUSTOM_TO)
            val custom = range == TimeRange.CUSTOM && from != null && to != null && from < to
            return FilterSelection(
                uid = state.get<Int>(KEY_UID),
                appLabel = state.get<String>(KEY_APP_LABEL),
                countryCode = state.get<String>(KEY_CC),
                proto =
                    state.get<String>(KEY_PROTO)?.let { name -> ProtoFilter.entries.firstOrNull { it.name == name } }
                        ?: ProtoFilter.ALL,
                domain = state.get<String>(KEY_DOMAIN).orEmpty(),
                range = if (range == null || (range == TimeRange.CUSTOM && !custom)) TimeRange.DAY else range,
                customFromTs = from.takeIf { custom },
                customToTs = to.takeIf { custom },
                includeFailed = state.get<Boolean>(KEY_FAILED) ?: false,
            )
        }
    }
}

/**
 * Days of a custom range. The date picker works with UTC midnights; the
 * range covers whole days of [zone] (the user's days), end exclusive.
 */
internal object CustomDays {
    fun fromPicker(
        startUtcMs: Long,
        endUtcMs: Long,
        zone: ZoneId,
    ): Pair<Long, Long> {
        val first = utcDate(minOf(startUtcMs, endUtcMs))
        val last = utcDate(maxOf(startUtcMs, endUtcMs))
        return startOf(first, zone) to startOf(last.plusDays(1), zone)
    }

    /** The picker selection (UTC midnights of the first and last day) of a saved range. */
    fun toPicker(
        fromTs: Long,
        toTs: Long,
        zone: ZoneId,
    ): Pair<Long, Long> {
        val first = Instant.ofEpochMilli(fromTs).atZone(zone).toLocalDate()
        val last = Instant.ofEpochMilli(toTs - 1).atZone(zone).toLocalDate()
        return utcMidnight(first) to utcMidnight(last)
    }

    /** The last day the picker offers (UTC midnight of today in [zone]): no future days (finding 83). */
    fun latestPickable(
        now: Long,
        zone: ZoneId,
    ): Long = utcMidnight(Instant.ofEpochMilli(now).atZone(zone).toLocalDate())

    private fun utcDate(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()

    private fun utcMidnight(date: LocalDate): Long = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun startOf(
        date: LocalDate,
        zone: ZoneId,
    ): Long = date.atStartOfDay(zone).toInstant().toEpochMilli()
}

/** The filters as the UI shows them (ADR-062: texts ready, no logic in the composables). */
data class FiltersUiState(
    /** Label of the chosen app, null = all apps. */
    val app: String? = null,
    /** Name of the chosen country, null = all countries. */
    val country: String? = null,
    val proto: ProtoFilter = ProtoFilter.ALL,
    val range: TimeRange = TimeRange.DAY,
    /** "Last 24 hours", or the days of a custom range. */
    val rangeLabel: String = "",
    /** UTC midnights for the date range picker, null without a custom range. */
    val customPickerStart: Long? = null,
    val customPickerEnd: Long? = null,
    /** UTC midnight of today: later days cannot be picked. */
    val customPickerLatest: Long = Long.MAX_VALUE,
    val includeFailed: Boolean = false,
    /** Any filter set: the "clear filters" action is shown. */
    val narrowed: Boolean = false,
    /** Changes whenever the lists ask the database something else: the lists go back to the top. */
    val listKey: Int = 0,
)

/** Which filter menu is open. */
enum class ChoiceKind { APP, COUNTRY }

/** One entry of the app or country menu. */
data class FilterChoice(
    /** UID or country code. */
    val key: String,
    val label: String,
    /** "12 connections". */
    val detail: String,
)

/** The app or country menu: read from the database when it opens, for the current range. */
sealed interface ChoicesState {
    data object Closed : ChoicesState

    data class Loading(
        val kind: ChoiceKind,
    ) : ChoicesState

    data class Ready(
        val kind: ChoiceKind,
        val choices: List<FilterChoice>,
    ) : ChoicesState
}
