pluginManagement {
    repositories { gradlePluginPortal(); google(); mavenCentral() }
}
rootProject.name = "dependeasy-bootstrap"

val checkout = settingsDir.parentFile.parentFile
if (checkout.resolve(".git").exists() && !settingsDir.parentFile.resolve(".git").exists()) {
    val kotlinState = checkout.resolve(".stash/dependeasy/buildSrc/kotlin").absolutePath
    gradle.lifecycle.beforeProject {
        val key = "kotlin.project.persistent.dir"
        extensions.extraProperties[key] = providers.gradleProperty(key).getOrElse(kotlinState)
    }
}
