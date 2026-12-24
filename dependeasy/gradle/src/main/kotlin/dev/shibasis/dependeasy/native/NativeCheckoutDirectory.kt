package dev.shibasis.dependeasy.native

import org.gradle.api.Project
import org.gradle.api.file.Directory
import org.gradle.api.provider.Provider

internal fun Project.nativeCheckoutDirectory(): Provider<Directory> {
    val root = rootProject
    val key = "dependeasy.native.checkoutDirectory"
    val fallback = root.extensions.extraProperties.properties[key]?.toString() ?: ".github_modules"
    val base = root.layout.projectDirectory
    return root.providers.gradleProperty(key).orElse(fallback).map {
        require(it.isNotBlank()) { "$key must name a directory" }
        base.dir(it)
    }
}
