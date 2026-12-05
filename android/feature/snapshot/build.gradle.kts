// SPDX-License-Identifier: GPL-3.0-or-later

// Guided reference recording, snapshot export/import, comparison (docs/plans/M1.md §2).
plugins {
    alias(libs.plugins.hopwatch.android.library)
    alias(libs.plugins.hopwatch.android.compose)
}

android {
    namespace = "dev.hopwatch.feature.snapshot"
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:data"))

    // rememberLauncherForActivityResult: the system file pickers (SAF) of export and import.
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
}
