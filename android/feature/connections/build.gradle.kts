// SPDX-License-Identifier: GPL-3.0-or-later

// Live and historical connection list, flow detail, filters (docs/plans/M1.md §2).
plugins {
    alias(libs.plugins.hopwatch.android.library)
    alias(libs.plugins.hopwatch.android.compose)
}

android {
    namespace = "dev.hopwatch.feature.connections"
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:data"))

    // BackHandler: the system back closes the flow detail before the list.
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.paging.common)
    implementation(libs.androidx.paging.compose)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.androidx.paging.testing)
}
