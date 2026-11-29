// SPDX-License-Identifier: GPL-3.0-or-later

// Domain models, snapshot format and diff, Public Suffix List (docs/plans/M1.md §2).
plugins {
    alias(libs.plugins.hopwatch.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.hopwatch.core.model"
}

dependencies {
    // Snapshot export/import (hopwatch-snapshot-v1, ADR-046).
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
}
