package dev.shibasis.reaktor.tooling.gate

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NativeGateLibraryTest {
    @Test
    fun withNothingConfiguredAutoStaysPureKotlinAndNativeSaysWhy() {
        assertNull(NativeGateLibrary.configured(property = "", environment = null))
        assertNull(NativeGateLibrary.configured(property = null, environment = " "))
        val unconfigured = NativeGateLibrary.kernel(property = "", environment = null).exceptionOrNull()
        assertTrue("no library is configured" in unconfigured?.message.orEmpty())
        val configured = System.getProperty(NativeGateLibrary.PROPERTY).orEmpty().isNotBlank() ||
            System.getenv(NativeGateLibrary.ENVIRONMENT).orEmpty().isNotBlank()
        if (!configured) {
            assertSame(PolicyKernel, GateKernel.select())
            val native = assertFailsWith<IllegalStateException> { GateKernel.select(GateKernelBackend.NativeCpp) }
            assertTrue("no library is configured" in native.message.orEmpty())
        }
    }

    @Test
    fun aPrivateLibraryResolvesToItsCanonicalPathEvenThroughALink() = inPrivateDirectory { directory ->
        val library = file(directory.resolve("librgate.dylib"), "rw-------")
        val link = Files.createSymbolicLink(directory.resolve("current.dylib"), library)
        val canonical = library.toRealPath()
        assertEquals(canonical, NativeGateLibrary.configured(property = link.toString(), environment = null))
        assertEquals(canonical, NativeGateLibrary.configured(property = null, environment = library.toString()))
        assertEquals(canonical, NativeGateLibrary.configured(property = library.toString(), environment = "/elsewhere"))
    }

    @Test
    fun aRelativeSharedOrReplaceableLibraryIsNeverLoaded() = inPrivateDirectory { directory ->
        assertFailsWith<IllegalArgumentException> { NativeGateLibrary.trusted(Path.of("librgate.dylib")) }
        assertFailsWith<NoSuchFileException> { NativeGateLibrary.trusted(directory.resolve("missing.dylib")) }
        val writable = file(directory.resolve("shared.dylib"), "rw-rw-rw-")
        val shared = assertFailsWith<IllegalArgumentException> { NativeGateLibrary.trusted(writable) }
        assertTrue("another account" in shared.message.orEmpty())
        val open = Files.createDirectory(directory.resolve("open"))
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxrwxrwx"))
        val planted = file(open.resolve("librgate.dylib"), "rw-------")
        val replaceable = assertFailsWith<IllegalArgumentException> { NativeGateLibrary.trusted(planted) }
        assertTrue("lets another account replace" in replaceable.message.orEmpty())
        val sticky = Files.createDirectory(directory.resolve("sticky"))
        Files.setAttribute(sticky, "unix:mode", STICKY_WORLD_WRITABLE)
        val kept = file(sticky.resolve("librgate.dylib"), "rw-------")
        assertEquals(kept.toRealPath(), NativeGateLibrary.trusted(kept))
        assertTrue(NativeGateLibrary.kernel(property = writable.toString(), environment = null).isFailure)
        assertTrue(NativeGateLibrary.kernel(property = planted.toString(), environment = null).isFailure)
    }

    @Test
    fun aTrustedFileThatIsNotTheLibraryFailsWithoutLoadingAnything() = inPrivateDirectory { directory ->
        val bogus = file(directory.resolve("librgate.dylib"), "rw-------")
        Files.writeString(bogus, "not a shared library")
        val failure = NativeGateLibrary.kernel(property = bogus.toString(), environment = null)
        assertTrue(failure.isFailure)
    }

    private fun file(path: Path, permissions: String): Path {
        Files.createFile(path)
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
        return path
    }

    private fun inPrivateDirectory(body: (Path) -> Unit) {
        val root = Files.createTempDirectory("rgate-trust")
        try {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
            body(root)
        } finally {
            Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    private companion object {
        const val STICKY_WORLD_WRITABLE = 0b001_111_111_111
    }
}
