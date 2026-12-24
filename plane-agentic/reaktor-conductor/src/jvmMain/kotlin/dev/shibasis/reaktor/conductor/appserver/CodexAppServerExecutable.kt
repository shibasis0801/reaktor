package dev.shibasis.reaktor.conductor.appserver

import java.io.File

internal const val BundledCodexExecutable = "Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS/codex"
internal const val CodexCliSetting = "REAKTOR_CODEX_CLI"

class CodexAppServerExecutable internal constructor(
    val command: String?,
    val finding: String? = null,
    internal val desktopApplication: File? = null,
) {
    internal fun requireCommand(): String = checkNotNull(command) { checkNotNull(finding) }
}

internal fun codexDesktopApplications(): List<File> =
    if (System.getProperty("os.name").startsWith("Mac", ignoreCase = true))
        listOf(File("/Applications/ChatGPT.app"), File(System.getProperty("user.home"), "Applications/ChatGPT.app"))
    else emptyList()

fun resolveCodexAppServerExecutable(): CodexAppServerExecutable =
    resolveCodexAppServerExecutable(System.getenv(CodexCliSetting), codexDesktopApplications())

internal fun resolveCodexAppServerExecutable(configured: String?, applications: List<File>): CodexAppServerExecutable {
    if (!configured.isNullOrBlank()) {
        val executable = File(configured)
        if (!executable.isAbsolute || !executable.isFile || !executable.canExecute())
            return CodexAppServerExecutable(null, "Codex app-server: set $CodexCliSetting to the absolute path of an executable file.")
        val suffix = "/$BundledCodexExecutable"
        val desktop = executable.path.takeIf { applications.isNotEmpty() && it.endsWith(suffix) }
            ?.removeSuffix(suffix)?.let(::File)?.takeIf { it.name.endsWith(".app") && it.isDirectory }
            ?: applications.firstOrNull(File::isDirectory)
        return CodexAppServerExecutable(executable.path, desktopApplication = desktop)
    }
    for (application in applications) {
        val executable = application.resolve(BundledCodexExecutable)
        if (executable.isFile && executable.canExecute())
            return CodexAppServerExecutable(executable.path, desktopApplication = application)
    }
    return CodexAppServerExecutable(
        "codex",
        "Codex app-server: desktop CLI not found. Using codex from PATH. Install ChatGPT.app or set $CodexCliSetting.",
        applications.firstOrNull(File::isDirectory),
    )
}
