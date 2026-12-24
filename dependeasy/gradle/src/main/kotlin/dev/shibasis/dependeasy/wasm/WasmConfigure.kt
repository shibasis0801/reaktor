package dev.shibasis.dependeasy.wasm

import dev.shibasis.dependeasy.common.Configuration
import dev.shibasis.dependeasy.common.KotlinDependencies
import dev.shibasis.dependeasy.handles.publishModuleOutput
import dev.shibasis.dependeasy.model.OutputKind
import dev.shibasis.dependeasy.model.Verification
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.targets.js.dsl.KotlinWasmJsTargetDsl
import org.jetbrains.kotlin.gradle.targets.js.dsl.KotlinWasmWasiTargetDsl

/** Configuration for Kotlin/WasmJS targets (Node.js and optional browser runtimes). */
class WasmJsConfiguration : Configuration<KotlinWasmJsTargetDsl>() {
    var moduleName: String? = null
    var nodejs: Boolean = true
    var browser: Boolean = false
}

/** Configuration for Kotlin/WasmWASI targets (Node.js WASI and optional Wasmtime runtimes). */
class WasmWasiConfiguration : Configuration<KotlinWasmWasiTargetDsl>() {
    var nodejs: Boolean = true
    var wasmtime: Boolean = false
}

@OptIn(ExperimentalWasmDsl::class)
fun KotlinMultiplatformExtension.wasmJsTarget(
    configuration: WasmJsConfiguration.() -> Unit = {},
) {
    val options = WasmJsConfiguration().apply(configuration)
    wasmJs {
        options.moduleName?.let { outputModuleName.set(it) }
        if (options.nodejs) {
            nodejs {
                testRuns.configureEach {
                    if (name == KotlinCompilation.TEST_COMPILATION_NAME) {
                        project.publishModuleOutput(
                            OutputKind.VerificationResults,
                            executionTask.map { it.reports.junitXml.outputLocation.get() },
                            Verification.WasmJs,
                            producer = executionTask,
                        )
                    }
                }
            }
        }
        if (options.browser) {
            browser()
        }
        binaries.library()
        options.targetModifier(this)
    }

    sourceSets.matching { it.name == "wasmJsMain" }.configureEach {
        options.sourceSetModifier(this)
        dependencies { options.dependencies(KotlinDependencies(this)) }
    }
    sourceSets.matching { it.name == "wasmJsTest" }.configureEach {
        dependencies { options.testDependencies(KotlinDependencies(this)) }
    }
}

@OptIn(ExperimentalWasmDsl::class)
fun KotlinMultiplatformExtension.wasmWasiTarget(
    configuration: WasmWasiConfiguration.() -> Unit = {},
) {
    val options = WasmWasiConfiguration().apply(configuration)
    wasmWasi {
        if (options.nodejs) {
            nodejs {
                testRuns.configureEach {
                    if (name == KotlinCompilation.TEST_COMPILATION_NAME) {
                        project.publishModuleOutput(
                            OutputKind.VerificationResults,
                            executionTask.map { it.reports.junitXml.outputLocation.get() },
                            Verification.WasmWasi,
                            producer = executionTask,
                        )
                    }
                }
            }
        }
        if (options.wasmtime) {
            wasmtime()
        }
        binaries.library()
        options.targetModifier(this)
    }

    sourceSets.matching { it.name == "wasmWasiMain" }.configureEach {
        options.sourceSetModifier(this)
        dependencies { options.dependencies(KotlinDependencies(this)) }
    }
    sourceSets.matching { it.name == "wasmWasiTest" }.configureEach {
        dependencies { options.testDependencies(KotlinDependencies(this)) }
    }
}
