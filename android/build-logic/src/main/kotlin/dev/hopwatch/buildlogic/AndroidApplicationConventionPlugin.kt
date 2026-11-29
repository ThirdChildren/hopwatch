// SPDX-License-Identifier: GPL-3.0-or-later

package dev.hopwatch.buildlogic

import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/** `hopwatch.android.application`: the shared settings plus targetSdk, for :app. */
class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("com.android.application")
            extensions.configure<ApplicationExtension> {
                configureAndroidCommon(this)
                defaultConfig {
                    targetSdk = TARGET_SDK
                }
            }
        }
    }
}
