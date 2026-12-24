import dev.shibasis.dependeasy.planes.ModuleProfile
import dev.shibasis.dependeasy.planes.ReaktorPlanes
import dev.shibasis.dependeasy.settings.includeReaktorModules

rootProject.name = "reaktor"

pluginManagement {
    includeBuild(
        listOf("../dependeasy", "dependeasy")
            .map { settingsDir.resolve(it).canonicalFile }
            .distinct()
            .filter { it.resolve("settings.gradle.kts").isFile }
            .let { builds ->
                checkNotNull(builds.singleOrNull()) {
                    "Expected one Dependeasy build at ../dependeasy or dependeasy. Found ${builds.size}."
                }.path
            },
    )
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

plugins {
    id("dev.shibasis.dependeasy.settings")
}

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

val moduleProfile = ModuleProfile.parse(providers.gradleProperty("reaktor.modules").orNull)
includeReaktorModules(moduleProfile)

// Workspace aggregate tasks require the full Dependeasy catalog. Slices use an empty root project.
if (moduleProfile != ModuleProfile.All) {
    rootProject.buildFileName = "build.gradle"
    dependencyResolutionManagement.repositories {
        mavenCentral()
        google()
        maven("https://jitpack.io") { content { includeGroupByRegex("com\\.github\\..*") } }
    }
    gradle.lifecycle.beforeProject {
        if (path == ":") group = ReaktorPlanes.group
    }
}

includeBuild(
    listOf("../dependeasy", "dependeasy").map { settingsDir.resolve(it).canonicalFile }
        .distinct().single { it.resolve("settings.gradle.kts").isFile },
)
