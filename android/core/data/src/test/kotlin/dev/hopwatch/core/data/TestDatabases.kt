// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data

import android.content.Context
import android.content.ContextWrapper
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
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
    fun inMemory(
        queryContext: CoroutineContext? = null,
        driver: SQLiteDriver = BundledSQLiteDriver(),
    ): HopDatabase =
        Room
            .inMemoryDatabaseBuilder<HopDatabase>(ContextWrapper(null))
            .configure(queryContext, driver)
            .build()

    /** A database file at [file] (for schema tests that create the file before Room opens it). */
    fun onFile(
        file: File,
        queryContext: CoroutineContext? = null,
    ): HopDatabase =
        Room
            .databaseBuilder<HopDatabase>(FileContext(file.parentFile!!), file.name)
            .configure(queryContext, BundledSQLiteDriver())
            .build()

    private fun RoomDatabase.Builder<HopDatabase>.configure(
        queryContext: CoroutineContext?,
        driver: SQLiteDriver,
    ) = apply {
        setDriver(driver)
        setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        queryContext?.let(::setQueryCoroutineContext)
    }

    /** Records the SQL of every statement prepared through it (P9c: no `COUNT` while paging). */
    class RecordingDriver(
        private val delegate: SQLiteDriver = BundledSQLiteDriver(),
    ) : SQLiteDriver by delegate {
        private val recorded = java.util.concurrent.ConcurrentLinkedQueue<String>()

        /** The statements prepared so far, oldest first. */
        val statements: List<String> get() = recorded.toList()

        fun clear() = recorded.clear()

        override fun open(fileName: String): SQLiteConnection = RecordingConnection(delegate.open(fileName))

        private inner class RecordingConnection(
            private val connection: SQLiteConnection,
        ) : SQLiteConnection by connection {
            override fun prepare(sql: String): SQLiteStatement {
                recorded += sql
                return connection.prepare(sql)
            }
        }
    }

    /** Resolves database names in [dir]; nothing else of the Android context is used. */
    private class FileContext(
        private val dir: File,
    ) : ContextWrapper(null) {
        override fun getDatabasePath(name: String): File = File(dir, name)

        override fun getApplicationContext(): Context = this
    }
}
