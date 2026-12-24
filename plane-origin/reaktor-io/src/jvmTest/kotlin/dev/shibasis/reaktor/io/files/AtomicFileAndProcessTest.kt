package dev.shibasis.reaktor.io.files

import dev.shibasis.reaktor.io.process.ProcessRunner
import dev.shibasis.reaktor.io.process.ProcessSpec
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class AtomicFileAndProcessTest {
    @Test
    fun durableFilesWritesAndReplacesWithoutLeavingTempFiles() {
        val dir = Files.createTempDirectory("reaktor-durable-store")
        try {
            val target = dir.resolve("nested/state.json")
            DurableFiles.replace(target, """{"v":1}""", Sync.FileAndDirectory, ownerOnly = true)
            assertEquals("""{"v":1}""", Files.readString(target))

            DurableFiles.replace(target, """{"v":2}""", Sync.FileAndDirectory, ownerOnly = true)
            assertEquals("""{"v":2}""", Files.readString(target))

            val siblings = Files.list(target.parent).use { it.toList() }
            assertEquals(listOf(target), siblings)
        } finally {
            dir.toFile().deleteTreeSafely(within = dir.parent.toFile())
        }
    }

    @Test
    fun processRunnerCapturesOutputTruncatesSafelyAndEnforcesTimeout() {
        val ok = ProcessRunner.run(
            ProcessSpec(
                command = listOf("/bin/sh", "-c", "printf 'hello'; printf 'err' >&2"),
                timeout = 5.seconds,
            ),
        )
        assertTrue(ok.succeeded)
        assertEquals("hello", ok.stdout)
        assertEquals("err", ok.stderr)
        assertFalse(ok.stdoutTruncated)

        val capped = ProcessRunner.run(
            ProcessSpec(
                command = listOf("/bin/sh", "-c", "printf '0123456789abcdef'"),
                timeout = 5.seconds,
                maxOutputBytes = 6,
            ),
        )
        assertTrue(capped.succeeded)
        assertEquals("012345", capped.stdout)
        assertTrue(capped.stdoutTruncated)

        val timedOut = ProcessRunner.run(
            ProcessSpec(
                command = listOf("/bin/sh", "-c", "sleep 5"),
                timeout = 150.milliseconds,
            ),
        )
        assertTrue(timedOut.timedOut)
        assertFalse(timedOut.succeeded)
    }
}
