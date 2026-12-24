package dev.shibasis.dependeasy.tasks

import org.gradle.api.Project
import org.gradle.api.tasks.TaskProvider

/** Registers a CMake/Emscripten WebAssembly build task for a configured native module. */
fun Project.wasmCmake(): TaskProvider<KotlinCMakeTask>? = kotlinCmake(CmakePlatform.Wasm())
