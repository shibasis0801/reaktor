package dev.shibasis.dependeasy.cloudflare

import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.workers.WorkerFleetKernel
import dev.shibasis.dependeasy.process.KernelSpecOwner
import org.gradle.api.DefaultTask
import org.gradle.api.file.*
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*

@CacheableTask
abstract class WorkerFleetTask : DefaultTask(), KernelSpecOwner {
    @get:Input abstract val declaration: Property<String>
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val configurations: ConfigurableFileCollection
    @get:Internal abstract val root: DirectoryProperty
    @get:OutputFiles abstract val finalConfigurations: ConfigurableFileCollection
    @get:OutputFile abstract val contract: RegularFileProperty
    @get:Internal override val kernelSpec: KernelSpec.WorkerFleet
        get() = BuildModelReader.json.decodeFromString(declaration.get())

    @TaskAction fun write() {
        val spec = kernelSpec
        val boundary = root.get().asFile.canonicalFile
        val folders = ExternalFolders(boundary)
        fun input(path: String) = folders.resolveSource(path, "Fleet configuration").readText()
        val sources = WorkerFleetKernel.configurationSources(spec).associateWith(::input)
        val rendered = WorkerFleetKernel.render(spec, sources, folders)
        val allowed = (finalConfigurations.files + contract.get().asFile).map { it.absoluteFile.normalize() }.toSet()
        rendered.forEach { (path, text) ->
            val output = folders.resolve(path, "Fleet configuration output")
            require(output in allowed && output == boundary.resolve(path).normalize())
            output.parentFile.mkdirs(); output.writeText(text)
        }
    }
}
