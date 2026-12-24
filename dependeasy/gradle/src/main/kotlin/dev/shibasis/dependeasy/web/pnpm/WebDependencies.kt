package dev.shibasis.dependeasy.web.pnpm

import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.web.web
import org.jetbrains.kotlin.gradle.plugin.KotlinDependencyHandler

val kotlinWrapper: (String) -> String = Versions.Kotlin::wrapper

fun KotlinDependencyHandler.kotlinWrappers() {
    api(project.dependencies.platform(Versions.Kotlin.WrappersBom))
    api(kotlinWrapper("js"))
    api(kotlinWrapper("browser"))
    api(kotlinWrapper("web"))
    api(kotlinWrapper("typescript"))
}

fun KotlinDependencyHandler.react() {
    api(kotlinWrapper("css"))
    api(kotlinWrapper("typescript"))
    api(kotlinWrapper("emotion-react"))
    api(kotlinWrapper("react"))
    api(kotlinWrapper("react-use"))
    api(kotlinWrapper("react-dom"))
}

fun KotlinDependencyHandler.webCoroutines() {
    api(Versions.Kotlin.CoroutinesJs)
}

fun KotlinDependencyHandler.webNetworking() {
    api(Versions.Kotlin.KtorJs)
}

