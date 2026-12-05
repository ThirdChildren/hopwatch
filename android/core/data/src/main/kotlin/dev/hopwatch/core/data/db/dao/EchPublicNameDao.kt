// SPDX-License-Identifier: GPL-3.0-or-later
package dev.hopwatch.core.data.db.dao

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import dev.hopwatch.core.data.db.entities.EchPublicNameEntity

/** `ech_public_names` (ADR-075). */
@Dao
interface EchPublicNameDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(names: List<EchPublicNameEntity>): List<Long>

    /** A name seen again: `lastSeen` only moves forward, `firstSeen` only backward. */
    @Query(
        "UPDATE ech_public_names SET firstSeen = MIN(firstSeen, :firstSeen), lastSeen = MAX(lastSeen, :lastSeen) " +
            "WHERE name = :name",
    )
    suspend fun touch(
        name: String,
        firstSeen: Long,
        lastSeen: Long,
    ): Int

    /** The most recent names seen since [sinceTs], at most [limit] (`echFronts` of the config). */
    @Query("SELECT name FROM ech_public_names WHERE lastSeen >= :sinceTs ORDER BY lastSeen DESC, name LIMIT :limit")
    suspend fun recent(
        sinceTs: Long,
        limit: Int,
    ): List<String>

    @Query("SELECT * FROM ech_public_names ORDER BY name")
    suspend fun all(): List<EchPublicNameEntity>

    @Query("SELECT COUNT(*) FROM ech_public_names")
    suspend fun count(): Long
}
