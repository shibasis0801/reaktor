package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.workspace.ToolInstallKernel
import dev.shibasis.dependeasy.toolchain.ToolArchive
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.jupiter.api.io.TempDir
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ToolInstallKernelTest {
    @TempDir lateinit var directory: File

    private sealed interface Entry { val name: String }
    private data class Regular(override val name: String, val text: String, val mode: Int = 0b110100100) : Entry
    private data class Link(override val name: String, val target: String) : Entry

    private fun archive(format: ToolArchive, entries: List<Entry>): File {
        val file = directory.resolve("tool.${format.name}")
        val output = file.outputStream()
        val compressed = if (format == ToolArchive.TarXz) XZOutputStream(output, LZMA2Options()) else GZIPOutputStream(output)
        TarArchiveOutputStream(compressed).use { tar ->
            entries.forEach { entry ->
                when (entry) {
                    is Regular -> {
                        val bytes = entry.text.toByteArray()
                        tar.putArchiveEntry(TarArchiveEntry(entry.name).apply { size = bytes.size.toLong(); mode = entry.mode })
                        tar.write(bytes)
                    }
                    is Link -> tar.putArchiveEntry(TarArchiveEntry(entry.name, TarConstants.LF_SYMLINK).apply { linkName = entry.target })
                }
                tar.closeArchiveEntry()
            }
        }
        return file
    }

    private fun install(format: ToolArchive, vararg entries: Entry): File {
        val source = archive(format, entries.toList())
        val checksum = MessageDigest.getInstance("SHA-256").digest(source.readBytes()).joinToString("") { "%02x".format(it) }
        val installation = directory.resolve("installation/${format.name}")
        ToolInstallKernel.install(KernelSpec.InstallTool(source.toURI().toString(), checksum, "bin/run", installation.path, format.name, null, "tool/")) {}
        return installation
    }

    @Test fun `tar archives keep their links inside the installation`() {
        listOf(ToolArchive.TarGzip, ToolArchive.TarXz).forEach { format ->
            val installation = install(format,
                Regular("tool/bin/run-1", "#!/bin/sh\n", 0b111101101),
                Link("tool/bin/run", "run-1"),
                Link("tool/bin/notes", "../share/notes.txt"),
                Regular("tool/share/notes.txt", "notes"),
                Regular("elsewhere/skipped.txt", "skipped"))
            val run = installation.resolve("bin/run").toPath()
            assertTrue(Files.isSymbolicLink(run))
            assertEquals("run-1", Files.readSymbolicLink(run).toString())
            assertTrue(run.toFile().canExecute())
            assertEquals("notes", installation.resolve("bin/notes").readText())
            assertFalse(installation.resolve("elsewhere").exists())
            assertTrue(installation.resolve(".sha256").isFile)
        }
    }

    @Test fun `links that point outside the installation are refused`() {
        listOf("../../outside", "/etc/hosts").forEach { target ->
            assertFailsWith<IllegalArgumentException> {
                install(ToolArchive.TarXz, Regular("tool/bin/run", "run", 0b111101101), Link("tool/bin/escape", target))
            }
        }
    }

    @Test fun `links that leave through another link are refused`() {
        assertFailsWith<IllegalStateException> {
            install(ToolArchive.TarXz, Regular("tool/bin/run", "run", 0b111101101), Link("tool/sub/up", ".."), Link("tool/sub/escape", "up/.."))
        }
    }

    @Test fun `files are never written through a link that leaves the installation`() {
        assertFailsWith<IllegalArgumentException> {
            install(ToolArchive.TarXz, Link("tool/sub/up", ".."), Link("tool/sub/escape", "up/.."),
                Regular("tool/sub/escape/planted.txt", "planted"), Regular("tool/bin/run", "run", 0b111101101))
        }
        assertFalse(directory.resolve("installation/planted.txt").exists())
        assertFailsWith<IllegalArgumentException> {
            install(ToolArchive.TarXz, Link("tool/sub/up", ".."), Link("tool/sub/escape", "up/.."),
                Regular("tool/sub/escape/nested/planted.txt", "planted"), Regular("tool/bin/run", "run", 0b111101101))
        }
        assertFalse(directory.resolve("installation/nested").exists())
    }

    @Test fun `a file replaces an earlier link of the same name instead of writing through it`() {
        val installation = install(ToolArchive.TarXz, Link("tool/sub/up", ".."), Link("tool/sub/replaced", "up/../outside.txt"),
            Regular("tool/sub/replaced", "inside"), Regular("tool/bin/run", "run", 0b111101101))
        val replaced = installation.resolve("sub/replaced").toPath()
        assertFalse(Files.isSymbolicLink(replaced))
        assertEquals("inside", replaced.toFile().readText())
        assertFalse(directory.resolve("installation/outside.txt").exists())
    }
}
