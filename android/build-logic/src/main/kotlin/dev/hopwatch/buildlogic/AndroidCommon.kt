// SPDX-License-Identifier: GPL-3.0-or-later

package dev.hopwatch.buildlogic

import com.android.build.api.dsl.CommonExtension
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalog
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.gradle.dsl.KotlinBaseExtension
import org.jlleitschuh.gradle.ktlint.KtlintExtension

internal const val MIN_SDK = 29

// targetSdk stays 37 (ADR-017).
internal const val TARGET_SDK = 37

internal val Project.libs: VersionCatalog
    get() = extensions.getByType<VersionCatalogsExtension>().named("libs")

internal fun VersionCatalog.library(alias: String) =
    findLibrary(alias).orElseThrow {
        IllegalArgumentException("libs.$alias missing from the version catalog")
    }

/** Settings shared by every Android module (application and libraries). */
internal fun Project.configureAndroidCommon(android: CommonExtension) {
    android.apply {
        // API 37.2: Compose 1.13 (BOM 2026.11.01) requires compileSdk >= 37.1.
        compileSdk {
            version =
                release(37) {
                    minorApiLevel = 2
                }
        }
        // AGP 9: CommonExtension has no block functions for these, only getters.
        defaultConfig.minSdk = MIN_SDK
        lint.lintConfig = rootProject.file("lint.xml")
        lint.abortOnError = true
    }

    // Built-in Kotlin of AGP 9: the `kotlin` extension exists without the
    // org.jetbrains.kotlin.android plugin.
    extensions.configure<KotlinBaseExtension> {
        jvmToolchain(17)
    }

    // Same ktlint as the root project and build-logic (the catalog's `ktlint`),
    // not the ktlint-gradle default.
    pluginManager.apply("org.jlleitschuh.gradle.ktlint")
    extensions.configure<KtlintExtension> {
        version.set(libs.findVersion("ktlint").get().requiredVersion)
    }
}
