package dev.shibasis.dependeasy.verification

import dev.shibasis.dependeasy.model.testing.TestEnvironmentKernel
import org.gradle.api.Action
import org.gradle.api.Task
import org.gradle.api.file.Directory
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.gradle.process.CommandLineArgumentProvider
import java.io.File
import java.io.Serializable

fun Test.isolatedDirectory(property: String, directory: Provider<Directory>, create: List<String> = emptyList()) {
    val location = directory.get().asFile
    val boundary = project.layout.buildDirectory.get().asFile
    locationProperties(mapOf(property to location), mapOf(property to "build/" + location.relativeTo(boundary).invariantSeparatorsPath))
    doFirst(ResetDirectory(location, boundary, create))
}

fun Test.locationProperty(name: String, location: File) {
    locationProperties(mapOf(name to location), mapOf(name to location.relativeTo(project.projectDir).invariantSeparatorsPath))
}

/** Relocatable location property whose matching files also participate in task fingerprinting. */
fun Test.inputLocationProperty(name: String, location: File, vararg includes: String) {
    val files = if (includes.isEmpty()) project.fileTree(location) else project.fileTree(location) { include(*includes) }
    inputs.files(files).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("locationInput.$name")
    locationProperty(name, location)
}

internal fun Test.locationProperties(locations: Map<String, File>, declared: Map<String, String>) {
    if (locations.isEmpty()) return
    require(locations.keys == declared.keys) { "Every test location needs its declared form" }
    jvmArgumentProviders.add(TestLocations(declared, locations.mapValues { (_, location) -> location.absolutePath }))
}

private class TestLocations(
    @get:Input val declared: Map<String, String>,
    @get:Internal val locations: Map<String, String>,
) : CommandLineArgumentProvider {
    override fun asArguments() = locations.map { (name, location) -> "-D$name=$location" }
}

private class ResetDirectory(private val directory: File, private val boundary: File, private val create: List<String>) : Action<Task>, Serializable {
    override fun execute(task: Task) = TestEnvironmentKernel.prepare(directory, boundary, create)
}
