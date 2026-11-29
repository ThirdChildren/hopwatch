// SPDX-License-Identifier: GPL-3.0-or-later

package dev.hopwatch.buildlogic

import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * `hopwatch.android.library`: compileSdk 37.2, minSdk 29, JDK 17, shared lint,
 * ktlint, native libraries not stripped.
 */
class AndroidLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("com.android.library")
            extensions.configure<LibraryExtension> {
                configureAndroidCommon(this)
                // As in :app: native libraries of dependencies (e.g. the Compose
                // graphics-path one) are kept as shipped, so AGP's strip step
                // never looks for an NDK.
                packaging.jniLibs.keepDebugSymbols += "**/*.so"
            }
        }
    }
}
