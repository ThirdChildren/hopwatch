// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db

import android.content.Context
import androidx.room3.DaoReturnTypeConverters
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.paging.PagingSourceDaoReturnTypeConverter
import androidx.sqlite.driver.AndroidSQLiteDriver
import dev.hopwatch.core.data.db.dao.AppDao
import dev.hopwatch.core.data.db.dao.DnsQueryDao
import dev.hopwatch.core.data.db.dao.EchPublicNameDao
import dev.hopwatch.core.data.db.dao.FlowDao
import dev.hopwatch.core.data.db.dao.RetentionDao
import dev.hopwatch.core.data.db.dao.SessionDao
import dev.hopwatch.core.data.db.dao.SnapshotDao
import dev.hopwatch.core.data.db.entities.AppEntity
import dev.hopwatch.core.data.db.entities.AppVersionEntity
import dev.hopwatch.core.data.db.entities.DnsQueryEntity
import dev.hopwatch.core.data.db.entities.EchPublicNameEntity
import dev.hopwatch.core.data.db.entities.FlowEntity
import dev.hopwatch.core.data.db.entities.ReferenceSnapshotEntity
import dev.hopwatch.core.data.db.entities.SessionEntity
import kotlinx.coroutines.Dispatchers

/**
 * The capture database (docs/DATA_MODEL.md, ADR-044): Room 3 on the system
 * SQLite ([AndroidSQLiteDriver], no native library in the APK), schema
 * exported to `android/core/data/schemas/` and versioned. Version 1 until
 * gate G1; never a destructive fallback migration.
 */
@Database(
    entities = [
        SessionEntity::class,
        AppEntity::class,
        AppVersionEntity::class,
        FlowEntity::class,
        DnsQueryEntity::class,
        EchPublicNameEntity::class,
        ReferenceSnapshotEntity::class,
    ],
    version = HopDatabase.VERSION,
    exportSchema = true,
)
@DaoReturnTypeConverters(PagingSourceDaoReturnTypeConverter::class)
abstract class HopDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao

    abstract fun flowDao(): FlowDao

    abstract fun dnsQueryDao(): DnsQueryDao

    abstract fun appDao(): AppDao

    abstract fun echPublicNameDao(): EchPublicNameDao

    abstract fun retentionDao(): RetentionDao

    abstract fun snapshotDao(): SnapshotDao

    companion object {
        const val VERSION: Int = 1

        /** In the app's internal storage (`databases/`), excluded from backup and device transfer. */
        const val FILE_NAME: String = "hopwatch.db"

        /**
         * Opens (lazily, on first use) the database file. Room runs its
         * queries on [Dispatchers.IO]; the journal mode is WAL on all but
         * low-RAM devices.
         */
        fun open(context: Context): HopDatabase =
            Room
                .databaseBuilder<HopDatabase>(context.applicationContext, FILE_NAME)
                .setDriver(AndroidSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .build()
    }
}
