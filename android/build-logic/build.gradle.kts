// SPDX-License-Identifier: GPL-3.0-or-later

plugins {
    `kotlin-dsl`
    alias(libs.plugins.ktlint)
}

kotlin {
    jvmToolchain(17)
}

// Same ktlint as the root project; android/build.gradle.kts wires ktlintCheck
// and ktlintFormat of this build into the main ones.
ktlint {
    version.set(libs.versions.ktlint.get())
}

// The plugins are only compiled against: at runtime they come from the
// classpath of the main build (android/build.gradle.kts, `apply false`), so
// every module uses the same AGP, Kotlin, KSP and Room plugin instances.
dependencies {
    compileOnly(libs.android.gradle.api)
    compileOnly(libs.kotlin.gradle.plugin.api)
    compileOnly(libs.room3.gradle.plugin)
    compileOnly(libs.ktlint.gradle.plugin)
}

gradlePlugin {
    plugins {
        register("androidApplication") {
            id = "hopwatch.android.application"
            implementationClass = "dev.hopwatch.buildlogic.AndroidApplicationConventionPlugin"
        }
        register("androidLibrary") {
            id = "hopwatch.android.library"
            implementationClass = "dev.hopwatch.buildlogic.AndroidLibraryConventionPlugin"
        }
        register("androidCompose") {
            id = "hopwatch.android.compose"
            implementationClass = "dev.hopwatch.buildlogic.AndroidComposeConventionPlugin"
        }
        register("androidRoom") {
            id = "hopwatch.android.room"
            implementationClass = "dev.hopwatch.buildlogic.AndroidRoomConventionPlugin"
        }
    }
}
