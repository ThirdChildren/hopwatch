// SPDX-License-Identifier: GPL-3.0-or-later

// Convention plugins for the Android modules (docs/plans/M1.md, P0b). Included
// from android/settings.gradle.kts with pluginManagement { includeBuild(...) }.
// Same repositories and version catalog as the main build; dependency
// verification uses the root build's gradle/verification-metadata.xml.

pluginManagement {
    repositories {
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"
