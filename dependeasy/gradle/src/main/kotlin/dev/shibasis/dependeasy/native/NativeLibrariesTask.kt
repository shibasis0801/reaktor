package dev.shibasis.dependeasy.native

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.Sync

@CacheableTask
abstract class NativeLibrariesTask : Sync() {
    @get:OutputDirectory abstract val generatedDirectory: DirectoryProperty
    init { into(generatedDirectory) }
}
