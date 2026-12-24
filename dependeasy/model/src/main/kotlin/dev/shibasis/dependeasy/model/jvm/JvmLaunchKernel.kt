package dev.shibasis.dependeasy.model.jvm

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.OptionType
import dev.shibasis.dependeasy.model.argument
import java.io.File

data class JvmRuntime(val jars: List<File>, val modules: List<String>)

object JvmLaunchKernel {
    fun classpath(paths: List<String>, output: File) {
        output.parentFile.mkdirs()
        output.writeText(paths.joinToString("\n"))
    }

    fun arguments(environment: ProgramEnvironmentSpec, root: File): List<String> = environment.inputs.flatMap { input ->
        val value = if (input.option.value.isBlank() && input.whenBlank == ProgramFallback.BuildRoot)
            root.absolutePath else input.option.value
        require(!input.required || value.isNotBlank()) { "Program needs option ${input.option.name}" }
        when (input.option.type) {
            OptionType.Boolean -> {
                require(input.prefix.isNotBlank()) { "A boolean program argument needs its flag" }
                if (value.toBooleanStrict()) listOf(input.prefix) else emptyList()
            }
            OptionType.String, OptionType.Integer ->
                if (value.isNotEmpty()) listOf(input.prefix + value) else emptyList()
        }
    }

    fun packaged(directory: File, packageName: String): JvmRuntime {
        val release = directory.walkTopDown().single { it.isFile && it.name == "release" &&
            it.readLines().any { line -> line.startsWith("MODULES=") } }
        val modules = release.readLines().single { it.startsWith("MODULES=") }
            .substringAfter('=').trim('"').split(' ')
        val configuration = directory.walkTopDown().single { it.name == "$packageName.cfg" }
        val jars = configuration.readLines().filter { it.startsWith("app.classpath=") }.map {
            File(configuration.parentFile, it.substringAfter("\$APPDIR/"))
        }
        check(jars.isNotEmpty() && jars.all(File::isFile)) { "Packaged runtime classpath is incomplete" }
        return JvmRuntime(jars, modules)
    }

    fun command(executable: String, classpath: String, mainClass: String, arguments: List<String>,
        jvmArguments: List<String>, relativeClasspath: String?): String {
        val cp = if (relativeClasspath != null) "\"\$here/$relativeClasspath/*\"" else quote(classpath)
        val java = (listOf(executable) + jvmArguments).joinToString(" ", transform = ::quote)
        return "$java -cp $cp " + (listOf(mainClass) + arguments).joinToString(" ", transform = ::quote)
    }

    fun launcher(command: String, relative: Boolean, output: File) {
        output.parentFile.mkdirs()
        val base = if (relative) "here=\$(cd \"\$(dirname \"\$0\")/..\" && pwd)\n" else ""
        output.writeText("#!/bin/sh\n${base}exec $command \"\$@\"\n")
        check(output.setExecutable(true)) { "Could not enable launcher $output" }
    }

    fun archiveNames(jars: List<File>): Map<String, String> {
        val files = jars.distinctBy { it.canonicalPath }
        require(files.all { it.isFile && it.extension == "jar" })
        val counts = files.groupingBy { it.name }.eachCount()
        return files.associate { file -> file.canonicalPath to
            if (counts.getValue(file.name) > 1) BuildModelReader.digest(file).take(16) + "-" + file.name else file.name }
    }

    fun archive(mainClass: String, jars: List<File>, relativeClasspath: String, jvmArguments: List<String>, output: File) {
        require(mainClass.isNotBlank() && jars.isNotEmpty() && jars.all { it.isFile && it.extension == "jar" })
        val names = archiveNames(jars)
        require(jvmArguments.all { it == "--enable-native-access=ALL-UNNAMED" }) { "Unsupported JVM archive argument" }
        val manifest = java.util.jar.Manifest().apply {
            mainAttributes[java.util.jar.Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[java.util.jar.Attributes.Name.MAIN_CLASS] = mainClass
            if ("--enable-native-access=ALL-UNNAMED" in jvmArguments)
                mainAttributes.putValue("Enable-Native-Access", "ALL-UNNAMED")
            mainAttributes[java.util.jar.Attributes.Name.CLASS_PATH] = names.values.distinct().sorted().joinToString(" ") { name ->
                java.net.URI(null, null, "$relativeClasspath/$name", null).toASCIIString()
            }
        }
        output.parentFile.mkdirs()
        java.util.jar.JarOutputStream(output.outputStream(), manifest).use { }
    }

    private fun quote(value: String) = "'${value.replace("'", "'\"'\"'")}'"
}
