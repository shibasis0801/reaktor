package dev.shibasis.dependeasy.model.testing

import dev.shibasis.dependeasy.model.ExternalFolders
import dev.shibasis.dependeasy.model.SourceSite
import dev.shibasis.dependeasy.model.jvm.compiledClasses
import dev.shibasis.dependeasy.model.jvm.compiledSourceFile
import java.io.File

object JvmTests {
    fun plan(classes: List<File>, sources: List<File>, root: File, build: String): List<ResolvedJvmTest> {
        val folders = ExternalFolders(root)
        return compiledClasses(classes).filter { it.tags.isNotEmpty() }.map { compiled ->
            val file = requireNotNull(compiled.source) { "Tagged test needs SourceFile metadata: ${compiled.name}" }
            val line = requireNotNull(compiled.line?.takeIf { it > 0 }) { "Tagged test needs source line metadata: ${compiled.name}" }
            val source = compiledSourceFile(compiled.name, file, sources)
            ResolvedJvmTest(compiled.name, compiled.tags, SourceSite(build, folders.identity(source, "Compiled source"), line))
        }
    }
}
