// SPDX-License-Identifier: GPL-3.0-or-later

// Room database, DAOs, event ingestion and retention arrive in P8a
// (docs/plans/M1.md). Until then this file keeps the source set non-empty:
// with no Kotlin sources kspDebugKotlin is skipped before resolving the KSP
// classpath, so `--write-verification-metadata` misses those artifacts and the
// configuration cache later fails verification on them. Delete it once the
// module has real sources.
package dev.hopwatch.core.data

/** Placeholder declaration (ktlint rejects a file with only a package). */
internal object CoreData
