// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data

import android.content.Context
import android.content.ContextWrapper
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.hopwatch.core.data.db.HopDatabase
import java.io.File
import kotlin.coroutines.CoroutineContext

/**
 * Room on the host JVM (P8a spike): the bundled SQLite driver instead of the
 * system one, WAL set explicitly (AUTOMATIC calls `getSystemService`). With
 * [queryContext] = the test dispatcher, every query runs on the test thread,
 * so virtual time and database work interleave deterministically.
 */
object TestDatabases {
    fun inMemory(queryContext: CoroutineContext? = null): HopDatabase =
        Room
            .inMemoryDatabaseBuilder<HopDatabase>(ContextWrapper(null))
            .configure(queryContext)
            .build()

    /** A database file at [file] (for schema tests that create the file before Room opens it). */
    fun onFile(
        file: File,
        queryContext: CoroutineContext? = null,
    ): HopDatabase =
        Room
            .databaseBuilder<HopDatabase>(FileContext(file.parentFile!!), file.name)
            .configure(queryContext)
            .build()

    private fun RoomDatabase.Builder<HopDatabase>.configure(queryContext: CoroutineContext?) =
        apply {
            setDriver(BundledSQLiteDriver())
            setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            queryContext?.let(::setQueryCoroutineContext)
        }

    /** Resolves database names in [dir]; nothing else of the Android context is used. */
    private class FileContext(
        private val dir: File,
    ) : ContextWrapper(null) {
        override fun getDatabasePath(name: String): File = File(dir, name)

        override fun getApplicationContext(): Context = this
    }
}
