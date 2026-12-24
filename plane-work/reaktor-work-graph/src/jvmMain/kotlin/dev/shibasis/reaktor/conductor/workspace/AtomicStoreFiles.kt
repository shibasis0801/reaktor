package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.core.digest.Sha256
import dev.shibasis.reaktor.io.files.DurableFiles
import dev.shibasis.reaktor.io.files.Sync
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

internal fun digest(text: String): String = Sha256.hex(text.encodeToByteArray())

internal fun privateDirectory(path: Path) {
    Files.createDirectories(path)
    Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
}

internal fun atomicWrite(path: Path, text: String) {
    DurableFiles.replace(path, text, sync = Sync.File, ownerOnly = true)
}
