// SPDX-License-Identifier: GPL-3.0-or-later

// Room 3 database, DAOs, event ingestion, retention (docs/plans/M1.md §2, ADR-044).
// Room runtime, compiler (KSP) and schema export come from hopwatch.android.room.
plugins {
    alias(libs.plugins.hopwatch.android.library)
    alias(libs.plugins.hopwatch.android.room)
}

android {
    namespace = "dev.hopwatch.core.data"

    defaultConfig {
        // Room DAO and migration tests on an emulator (docs/TESTING.md), outside make ci.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}

dependencies {
    api(project(":core:model"))
    // EventIngestor is the EngineEventConsumer of EngineClient (decoded api.2 events).
    api(project(":core:engine"))

    // AndroidSQLiteDriver: the system SQLite, no native library in the APK.
    // sqlite-bundled must never be an implementation/runtime dependency.
    implementation(libs.androidx.sqlite.framework)
    // PagingSource from DAO queries (paging-common comes with it).
    api(libs.androidx.room3.paging)
    api(libs.kotlinx.coroutines.android)
    // dns_queries.answers is a JSON array of strings.
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.androidx.paging.testing)
    testImplementation(libs.androidx.room3.testing)
    // Host-JVM SQLite: DAO, ingestor and schema tests run in make ci (P8a spike).
    testImplementation(libs.androidx.sqlite.bundled.jvm)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.room3.testing)
}
