package dev.shibasis.dependeasy.web

import org.gradle.api.Project
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.PathSensitivity
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.support.serviceOf
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.targets.js.dsl.KotlinJsBinaryMode
import org.jetbrains.kotlin.gradle.targets.js.ir.Executable
import org.jetbrains.kotlin.gradle.targets.js.ir.KotlinJsIrTarget

internal fun Project.kotlinNodeTests(vararg imports: Any) {
    val preloads = imports.map(::file)
    val archives = serviceOf<ArchiveOperations>()
    extensions.getByType<KotlinMultiplatformExtension>().targets.withType(KotlinJsIrTarget::class.java).configureEach {
        val target = this
        val compilation = compilations.getByName(KotlinCompilation.TEST_COMPILATION_NAME)
        val sourceConfig = configurations.getByName(compilation.compileDependencyConfigurationName)
        val dependencyHandler = dependencies
        val configName = "dependeasySkikoNodeTestRuntime${target.name.replaceFirstChar(Char::uppercaseChar)}"
        val skikoConfig = configurations.findByName(configName) ?: configurations.create(configName) {
            isCanBeConsumed = false
            isCanBeResolved = true
            defaultDependencies {
                val version = sourceConfig.incoming.resolutionResult.allComponents.mapNotNull {
                    it.moduleVersion?.takeIf { module -> module.group == "org.jetbrains.skiko" }?.version
                }.distinct().single()
                add(dependencyHandler.create("org.jetbrains.skiko:skiko-js-wasm-runtime:$version"))
            }
        }
        val runtime = skikoConfig.elements.map { locations -> locations.map { archives.zipTree(it.asFile) } }
        val prepare = tasks.register<Copy>("${target.name}PrepareNodeTestRuntime") {
            from(runtime)
            include("skiko.mjs", "skiko.wasm", "skikod8.mjs", "js-reexport-symbols.mjs")
        }
        compilation.binaries.withType(Executable::class.java).configureEach {
            if (mode == KotlinJsBinaryMode.DEVELOPMENT) {
                val sync = linkSyncTask
                prepare.configure {
                    dependsOn(sync)
                    into(sync.map { it.destinationDirectory.get() })
                }
            }
        }
        nodejs {
            testRuns.configureEach {
                if (name == KotlinCompilation.TEST_COMPILATION_NAME) executionTask.configure {
                    dependsOn(prepare)
                    nodeJsArgs += preloads.flatMap { listOf("--import", it.absolutePath) }
                    inputs.files(preloads).withPathSensitivity(PathSensitivity.RELATIVE)
                }
            }
        }
    }
}
