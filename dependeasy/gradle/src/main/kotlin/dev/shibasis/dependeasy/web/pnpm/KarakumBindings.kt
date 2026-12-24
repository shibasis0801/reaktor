package dev.shibasis.dependeasy.web.pnpm

import dev.shibasis.dependeasy.model.KernelSpec
import dev.shibasis.dependeasy.process.ProcessTask
import dev.shibasis.dependeasy.web.web
import kotlinx.serialization.json.*
import org.gradle.api.file.ProjectLayout
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import javax.inject.Inject

@CacheableTask
abstract class KarakumBindings : ProcessTask() {
    @get:Inject abstract val projectLayout: ProjectLayout
    @get:Input abstract val configuration: Property<String>
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val configurationFile: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE) abstract val entryFile: RegularFileProperty
    init {
        configurationFile.convention(workingDirectory.file(configuration))
        entryFile.convention(projectLayout.file(configurationFile.map { config ->
            val input = Json.parseToJsonElement(config.asFile.readText()).jsonObject.getValue("input").jsonPrimitive.content
            config.asFile.parentFile.resolve(input)
        }))
    }
    override fun commandArguments() = (kernelSpec as KernelSpec.KarakumBindings).execution.arguments
    @get:Internal override val kernelSpec: KernelSpec get() {
        val spec = KernelSpec.KarakumBindings(executionSpec(arguments.get()), configuration.get())
        return spec.copy(execution = dev.shibasis.dependeasy.model.web.JavaScriptKernel.plan(spec))
    }
}
