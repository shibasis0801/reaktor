package dev.shibasis.reaktor.cloud

import dev.shibasis.dependeasy.files.deleteTreeSafely
import java.io.File
import java.nio.file.Files

internal class ConfigCheckout(val root: File) {
    val workspace = File(root, "operator").apply { mkdirs() }

    init {
        put(root, "settings.gradle.kts", """rootProject.name = "config-fixture"
            |includeBuild("operator")
            |""".trimMargin())
        put(workspace, "settings.gradle.kts", "")
        put(root, ".reaktor/shared-config", "operator\n")
        put(workspace, ".reaktor/shared-config", "1\n")
        git("init", "--quiet")
        git("add", "--", ".reaktor/shared-config", "operator/.reaktor/shared-config")
    }

    fun git(vararg args: String) {
        val process = ProcessBuilder("git", "-C", root.path, *args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { output }
    }

    fun put(base: File, path: String, content: String): File = File(base, path).apply {
        parentFile.mkdirs()
        writeText(content)
    }
}

internal fun <T> withConfigCheckout(check: (ConfigCheckout) -> T): T {
    val root = Files.createTempDirectory("reaktor-config").toFile().canonicalFile
    return try {
        check(ConfigCheckout(root))
    } finally {
        root.deleteTreeSafely(within = root.parentFile)
    }
}
