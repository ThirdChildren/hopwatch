// SPDX-License-Identifier: GPL-3.0-or-later

pluginManagement {
    // Convention plugins hopwatch.android.* (docs/plans/M1.md, P0b).
    includeBuild("build-logic")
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
    }
}

rootProject.name = "hopwatch"

include(":app")
include(":core:engine")
include(":core:model")
include(":core:data")
include(":feature:connections")
include(":feature:snapshot")
