pluginManagement {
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
        google()
        mavenCentral()
    }
}

rootProject.name = "fotlab"

// Single module: all first-party code lives in :app (`FOTLAB-STRUCT-000001`).
// Layers are packages under io.github.fotlab.fotlab (ui/ navigation/ data/),
// not separate Gradle modules. Adding a destination adds a package, not a module.
include(":app")
// NOTE: pmca has been split into its own independent Gradle project under
// pmca/ (separate build.gradle + settings.gradle, AGP 2.2.3 + compileSdk 10).
// It is NO LONGER a submodule of this root project — do NOT re-add an include().
