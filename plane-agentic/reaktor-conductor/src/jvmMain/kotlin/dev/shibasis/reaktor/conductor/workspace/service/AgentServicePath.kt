package dev.shibasis.reaktor.conductor.workspace.service

import java.io.File

// Finder and launchd do not inherit the interactive shell's Node/CLI installation paths.
internal fun agentServicePath(
    inherited: String? = System.getenv("PATH"),
    home: File = File(System.getProperty("user.home")),
): String = buildList {
    addAll(
        inherited.orEmpty()
            .split(File.pathSeparator)
            .mapNotNull(::normalizePathEntry)
            .filterNot(::isEphemeralPathEntry),
    )
    addAll(
        listOf(".local/bin", ".volta/bin", ".asdf/shims", ".local/share/mise/shims", ".bun/bin")
            .mapNotNull { normalizePathEntry(File(home, it).path) },
    )
    val versions = File(home, ".nvm/versions/node").listFiles().orEmpty()
        .filter { it.isDirectory }
        .sortedByDescending { it.lastModified() }
        .take(50)
    addAll(
        versions.map { File(it, "bin") }
            .filter { File(it, "codex").canExecute() || File(it, "claude").canExecute() }
            .mapNotNull { normalizePathEntry(it.path) },
    )
    addAll(listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/bin", "/usr/sbin", "/sbin"))
}.distinct().joinToString(File.pathSeparator)

private fun normalizePathEntry(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val cleaned = trimmed.trimEnd('/', '\\')
    if (cleaned.isEmpty()) return "/"
    return runCatching { File(cleaned).toPath().normalize().toString() }.getOrElse { cleaned }
}

private fun isEphemeralPathEntry(normalized: String): Boolean {
    val unix = normalized.replace('\\', '/')
    return unix == "/tmp" ||
        unix.startsWith("/tmp/") ||
        unix == "/private/tmp" ||
        unix.startsWith("/private/tmp/") ||
        unix == "/var/folders" ||
        unix.startsWith("/var/folders/") ||
        unix == "/private/var/folders" ||
        unix.startsWith("/private/var/folders/")
}
