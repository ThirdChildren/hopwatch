// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.feature.connections

import android.content.Context
import android.text.format.Formatter
import androidx.annotation.StringRes
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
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

    /** A byte count at the precision of a list row ("1.2 MB"). */
    fun bytes(value: Long): String

    /** A count with grouping ("1,234,567"). */
    fun number(value: Long): String

    /** Time of day with seconds, following the 12/24 h setting. */
    fun time(ts: Long): String

    /** Date and time with seconds. */
    fun dateTime(ts: Long): String
}

/**
 * [ConnectionsTexts] from the Application context. Thread safe: the
 * ViewModels format on `Dispatchers.Default`.
 */
class AndroidConnectionsTexts(
    context: Context,
) : ConnectionsTexts {
    private val app = context.applicationContext

    // SimpleDateFormat is not thread safe: one per formatting thread.
    private val timeFormat =
        ThreadLocal.withInitial {
            SimpleDateFormat(
                pattern(TIME_24H, TIME_12H),
                Locale.getDefault(),
            )
        }
    private val dateTimeFormat =
        ThreadLocal.withInitial { SimpleDateFormat(pattern(DATE_TIME_24H, DATE_TIME_12H), Locale.getDefault()) }
    private val numberFormat = ThreadLocal.withInitial { NumberFormat.getIntegerInstance() }

    override fun string(
        id: Int,
        vararg args: Any,
    ): String = app.getString(id, *args)

    override fun bytes(value: Long): String = Formatter.formatShortFileSize(app, value)

    override fun number(value: Long): String = numberFormat.get()!!.format(value)

    override fun time(ts: Long): String = timeFormat.get()!!.format(Date(ts))

    override fun dateTime(ts: Long): String = dateTimeFormat.get()!!.format(Date(ts))

    private fun pattern(
        skeleton24: String,
        skeleton12: String,
    ): String =
        AndroidDateFormat.getBestDateTimePattern(
            Locale.getDefault(),
            if (AndroidDateFormat.is24HourFormat(app)) skeleton24 else skeleton12,
        )

    private companion object {
        const val TIME_24H = "Hms"
        const val TIME_12H = "hmsa"
        const val DATE_TIME_24H = "yMMMdHms"
        const val DATE_TIME_12H = "yMMMdhmsa"
    }
}
