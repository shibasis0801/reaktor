pluginManagement { repositories { gradlePluginPortal(); google(); mavenCentral() } }
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
rootProject.name = "dependeasy"
include(":options", ":model", ":toolchain", ":style-rules", ":gradle")

val checkout = settingsDir.parentFile
if (checkout.resolve(".git").exists() && !settingsDir.resolve(".git").exists()) {
    val kotlinState = checkout.resolve(".stash/dependeasy/kotlin").absolutePath
    gradle.lifecycle.beforeProject {
        val key = "kotlin.project.persistent.dir"
        extensions.extraProperties[key] = providers.gradleProperty(key).getOrElse(kotlinState)
    }
}
