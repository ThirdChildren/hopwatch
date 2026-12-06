// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import android.content.Context
import android.text.format.Formatter
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.IllformedLocaleException
import java.util.Locale
import android.text.format.DateFormat as AndroidDateFormat

/**
 * Text the ViewModels put in the UI state (ADR-062: values arrive formatted,
 * the composables only show them). An interface, so the ViewModel tests run
 * on the JVM without Android resources.
 */
interface ConnectionsTexts {
    fun string(
        @StringRes id: Int,
        vararg args: Any,
    ): String

    /** A plural string for [count], formatted with [args]. */
    fun quantity(
        @PluralsRes id: Int,
        count: Int,
        vararg args: Any,
    ): String

    /** A byte count at the precision of a list row ("1.2 MB"). */
    fun bytes(value: Long): String

    /** A count with grouping ("1,234,567"). */
    fun number(value: Long): String

    /** Time of day with seconds, following the 12/24 h setting. */
    fun time(ts: Long): String

    /** Date and time with seconds. */
    fun dateTime(ts: Long): String

    /** A day ("5 Dec 2026"). */
    fun date(ts: Long): String

    /** Name of the country [code] (ISO 3166-1 alpha-2) in the user's language; the code if unknown. */
    fun countryName(code: String): String

    /**
     * Changes when the formats change (language, 12/24 h setting): rows
     * formatted before are formatted again (finding 55).
     */
    fun formatKey(): Any = Unit
}

/**
 * [ConnectionsTexts] from the Application context. Thread safe: the
 * ViewModels format on `Dispatchers.Default`. Date formats follow the
 * language and the 12/24 h setting of the moment (finding 55), not those of
 * the ViewModel's creation.
 */
class AndroidConnectionsTexts(
    context: Context,
) : ConnectionsTexts {
    private val app = context.applicationContext

    private data class FormatKey(
        val locale: Locale,
        val is24Hour: Boolean,
    )

    private class Formats(
        val key: FormatKey,
        val time: SimpleDateFormat,
        val dateTime: SimpleDateFormat,
        val date: SimpleDateFormat,
        val number: NumberFormat,
    )

    // SimpleDateFormat is not thread safe: one set per formatting thread.
    private val formats = ThreadLocal<Formats>()

    override fun formatKey(): Any = FormatKey(Locale.getDefault(), AndroidDateFormat.is24HourFormat(app))

    private fun formats(): Formats {
        val key = formatKey() as FormatKey
        formats.get()?.takeIf { it.key == key }?.let { return it }
        val locale = key.locale

        fun pattern(
            skeleton24: String,
            skeleton12: String,
        ) = AndroidDateFormat.getBestDateTimePattern(locale, if (key.is24Hour) skeleton24 else skeleton12)
        return Formats(
            key = key,
            time = SimpleDateFormat(pattern(TIME_24H, TIME_12H), locale),
            dateTime = SimpleDateFormat(pattern(DATE_TIME_24H, DATE_TIME_12H), locale),
            date = SimpleDateFormat(AndroidDateFormat.getBestDateTimePattern(locale, DATE), locale),
            number = NumberFormat.getIntegerInstance(locale),
        ).also(formats::set)
    }

    override fun string(
        id: Int,
        vararg args: Any,
    ): String = app.getString(id, *args)

    override fun quantity(
        id: Int,
        count: Int,
        vararg args: Any,
    ): String = app.resources.getQuantityString(id, count, *args)

    override fun bytes(value: Long): String = Formatter.formatShortFileSize(app, value)

    override fun number(value: Long): String = formats().number.format(value)

    override fun time(ts: Long): String = formats().time.format(Date(ts))

    override fun dateTime(ts: Long): String = formats().dateTime.format(Date(ts))

    override fun date(ts: Long): String = formats().date.format(Date(ts))

    override fun countryName(code: String): String =
        try {
            Locale
                .Builder()
                .setRegion(code)
                .build()
                .getDisplayCountry(Locale.getDefault())
                .ifBlank { code }
        } catch (_: IllformedLocaleException) {
            code
        }

    private companion object {
        const val TIME_24H = "Hms"
        const val TIME_12H = "hmsa"
        const val DATE_TIME_24H = "yMMMdHms"
        const val DATE_TIME_12H = "yMMMdhmsa"
        const val DATE = "yMMMd"
    }
}
