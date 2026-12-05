// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import dev.hopwatch.core.data.db.entities.AppEntity
import dev.hopwatch.core.data.db.entities.AppVersionEntity

/**
 * `apps` and `app_versions`. No UPSERT statement: the system SQLite of API 29
 * (3.22) does not have it. An app is inserted once (its `firstSeen` stays)
 * and then updated with [update] when the package changes.
 */
@Dao
interface AppDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(apps: List<AppEntity>): List<Long>

    /**
     * Everything but `firstSeen`. A row with a package is never replaced by
     * one without: a lookup that failed on binder would erase a good row (a
     * UID that went from one package to a `sharedUserId` keeps its first one).
     */
    @Query(
        "UPDATE apps SET packageName = :packageName, name = :name, label = :label, userId = :userId, " +
            "isSystem = :isSystem WHERE uid = :uid AND (:packageName IS NOT NULL OR packageName IS NULL)",
    )
    suspend fun update(
        uid: Int,
        packageName: String?,
        name: String,
        label: String,
        userId: Int,
        isSystem: Boolean,
    ): Int

    /** A version already known keeps its first `firstSeen`. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertVersionsIgnore(versions: List<AppVersionEntity>): List<Long>

    @Query("SELECT * FROM apps WHERE uid = :uid")
    suspend fun get(uid: Int): AppEntity?

    @Query("SELECT * FROM apps ORDER BY uid")
    suspend fun all(): List<AppEntity>

    @Query("SELECT * FROM app_versions WHERE packageName = :packageName ORDER BY firstSeen, versionCode")
    suspend fun versions(packageName: String): List<AppVersionEntity>

    @Query("SELECT COUNT(*) FROM apps")
    suspend fun count(): Long

    @Query("SELECT COUNT(*) FROM app_versions")
    suspend fun countVersions(): Long
}
