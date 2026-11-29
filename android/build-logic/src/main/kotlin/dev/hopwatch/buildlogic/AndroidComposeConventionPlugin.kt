// SPDX-License-Identifier: GPL-3.0-or-later

package dev.hopwatch.buildlogic

import com.android.build.api.dsl.CommonExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.dependencies

/**
 * `hopwatch.android.compose`: Compose compiler plugin, buildFeatures.compose and
 * the Compose BOM. Apply it after hopwatch.android.application or .library.
 */
class AndroidComposeConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("org.jetbrains.kotlin.plugin.compose")
            extensions.getByType(CommonExtension::class.java).buildFeatures.compose = true
            dependencies {
                add("implementation", platform(libs.library("androidx-compose-bom")))
            }
        }
    }
}
