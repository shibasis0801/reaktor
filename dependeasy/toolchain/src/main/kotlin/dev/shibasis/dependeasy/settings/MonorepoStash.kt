package dev.shibasis.dependeasy.settings

import org.gradle.api.initialization.Settings

/**
 * Routes Kotlin persistent compiler state, JS lockfiles, and native checkout caches into the
 * enclosing monorepo's `.stash/<bucket>` directory so sub-builds never dirty source folders.
 */
internal fun Settings.monorepoStash() {
    val checkout = generateSequence(settingsDir) { it.parentFile }
        .take(3)
        .firstOrNull { it.resolve(".git").exists() }
        ?: return
    val isMonorepoRoot = checkout == settingsDir &&
        checkout.resolve("dependeasy").isDirectory &&
        checkout.resolve("reaktor").isDirectory
    if (!isMonorepoRoot && settingsDir.resolve(".git").exists()) return

    val bucket = if (isMonorepoRoot) "root" else settingsDir.name
    val stashRoot = checkout.resolve(".stash/$bucket")
    val kotlinState = stashRoot.resolve("kotlin").absolutePath
    val lockStore = stashRoot.resolve("kotlin-js-store").absolutePath
    val nativeSources = stashRoot.resolve("native").absolutePath
    gradle.lifecycle.beforeProject {
        val key = "kotlin.project.persistent.dir"
        extensions.extraProperties[key] = providers.gradleProperty(key).getOrElse(kotlinState)
        if (!isMonorepoRoot && path == ":") {
            extensions.extraProperties["dependeasy.kotlin.js.lockFileDirectory"] = lockStore
            extensions.extraProperties["dependeasy.native.checkoutDirectory"] = nativeSources
        }
    }
}
