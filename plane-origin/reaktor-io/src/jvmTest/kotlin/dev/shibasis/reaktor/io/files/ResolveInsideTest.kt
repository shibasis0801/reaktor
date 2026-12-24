package dev.shibasis.reaktor.io.files

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ResolveInsideTest {
    @Test
    fun aPlainRelativeNameResolvesUnderTheRoot() {
        withRoot { root ->
            assertEquals(root.resolve("a/b.txt"), resolveInside(root, "a/b.txt"))
            assertEquals(root.resolve("a"), resolveInside(root, "./a"))
        }
    }

    @Test
    fun dotDotIsRefusedWhereverItAppears() {
        withRoot { root ->
            assertFailsWith<PathEscape> { resolveInside(root, "..") }
            assertFailsWith<PathEscape> { resolveInside(root, "../outside") }
            assertFailsWith<PathEscape> { resolveInside(root, "a/../../outside") }
            assertFailsWith<PathEscape> { resolveInside(root, "a/b/../../..") }
        }
    }

    @Test
    fun anAbsoluteCandidateCannotReplaceTheRoot() {
        withRoot { root ->
            assertFailsWith<PathEscape> { resolveInside(root, "/etc/passwd") }
            assertFailsWith<PathEscape> { resolveInside(root, root.parent.toString()) }
        }
    }

    @Test
    fun aNulByteIsRefusedBeforeItReachesASyscall() {
        withRoot { root ->
            assertFailsWith<PathEscape> { resolveInside(root, "a\u0000/../../etc/passwd") }
            assertFailsWith<PathEscape> { resolveInside(root, "safe\u0000") }
        }
    }

    @Test
    fun theRootItselfAndAnEmptyNameAreRefused() {
        withRoot { root ->
            assertFailsWith<PathEscape> { resolveInside(root, ".") }
            assertFailsWith<IllegalArgumentException> { resolveInside(root, "") }
        }
    }

    @Test
    fun aSymlinkInsideTheRootCannotReachOutsideIt() {
        withRoot { root ->
            val outside = Files.createTempDirectory("reaktor-outside")
            try {
                Files.writeString(outside.resolve("secret"), "s")
                Files.createSymbolicLink(root.resolve("escape"), outside)
                assertFailsWith<PathEscape> { resolveInside(root, "escape/secret") }
                assertFailsWith<PathEscape> { resolveInside(root, "escape") }
            } finally {
                outside.toFile().deleteTreeSafely(within = outside.parent.toFile())
            }
        }
    }

    @Test
    fun aLinkThatLeadsNowhereIsRefusedBeforeAWriteCreatesItsTarget() {
        withRoot { root ->
            val outside = Files.createTempDirectory("reaktor-outside-dangling")
            try {
                val target = outside.resolve("created-by-a-write")
                Files.createSymbolicLink(root.resolve("dangling"), target)
                assertFailsWith<PathEscape> { resolveInside(root, "dangling") }
                assertFailsWith<PathEscape> { resolveInside(root, "dangling/child") }
            } finally {
                outside.toFile().deleteTreeSafely(within = outside.parent.toFile())
            }
        }
    }

    @Test
    fun aRootThatDoesNotExistYetStillResolvesNamesUnderIt() {
        withRoot { root ->
            val unborn = root.resolve("not-yet")
            assertEquals(unborn.resolve("a/b"), resolveInside(unborn, "a/b"))
        }
    }

    @Test
    fun aLinkThatStaysInsideTheRootIsAllowed() {
        withRoot { root ->
            Files.createDirectories(root.resolve("real"))
            Files.createSymbolicLink(root.resolve("alias"), root.resolve("real"))
            assertEquals(root.resolve("alias/file"), resolveInside(root, "alias/file"))
        }
    }

    private fun withRoot(body: (Path) -> Unit) {
        val root = Files.createTempDirectory("reaktor-inside")
        try {
            body(root)
        } finally {
            root.toFile().deleteTreeSafely(within = root.parent.toFile())
        }
    }
}
