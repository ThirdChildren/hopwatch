// SPDX-License-Identifier: GPL-3.0-or-later

// Declaring the Kotlin compose/serialization plugins here also pins the Kotlin
// Gradle plugin used by AGP's built-in Kotlin to the catalog version.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ktlint)
}

ktlint {
    version.set(libs.versions.ktlint.get())
}
