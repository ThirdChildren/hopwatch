// SPDX-License-Identifier: GPL-3.0-or-later

package dev.hopwatch.buildlogic

import androidx.room3.gradle.RoomExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies

/**
 * `hopwatch.android.room`: KSP, the androidx.room3 plugin with the schema
 * exported to `schemas/` (versioned, ADR-044), Room runtime and compiler.
 * The SQLite driver (androidx.sqlite framework, system SQLite) is declared by
 * the module; sqlite-bundled never goes into the APK (docs/plans/M1.md §3).
 */
class AndroidRoomConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("com.google.devtools.ksp")
            pluginManager.apply("androidx.room3")
            extensions.configure<RoomExtension> {
                schemaDirectory("$projectDir/schemas")
            }
            dependencies {
                add("implementation", libs.library("androidx-room3-runtime"))
                add("ksp", libs.library("androidx-room3-compiler"))
            }
        }
    }
}
