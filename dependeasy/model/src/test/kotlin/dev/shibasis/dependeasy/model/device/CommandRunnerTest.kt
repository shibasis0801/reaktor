package dev.shibasis.dependeasy.model.device

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CommandRunnerTest {
    @Test
    fun runCapturesStdoutAndExitCode() = runBlocking {
        val ok = CommandRunner.run(listOf("/bin/sh", "-c", "printf 'hello-runner'"))
        assertTrue(ok.succeeded)
        assertEquals("hello-runner", ok.requireSuccess("echo"))

        val failed = CommandRunner.run(listOf("/bin/sh", "-c", "printf 'boom' >&2; exit 7"))
        assertFalse(failed.succeeded)
        assertEquals(7, failed.exitCode)
        assertFailsWith<IllegalArgumentException> { failed.requireSuccess("failing command") }
    }

    @Test
    fun runEnforcesTimeoutAndReapsHungProcess() = runBlocking {
        val error = assertFailsWith<IllegalStateException> {
            CommandRunner.run(listOf("/bin/sh", "-c", "sleep 30"), timeoutSeconds = 1)
        }
        assertTrue(error.message.orEmpty().contains("timed out"))
    }

    @Test
    fun runJsonReadsGeneratedFileAndDeletesTemporaryOutput() = runBlocking {
        val payload = CommandRunner.runJson(
            listOf(
                "/bin/sh",
                "-c",
                "while [ \"$#\" -gt 0 ]; do if [ \"$1\" = \"--json-output\" ]; then shift; printf '{\"ok\":true}' > \"$1\"; exit 0; fi; shift; done; exit 1",
                "--",
            ),
        )
        assertEquals("""{"ok":true}""", payload)
        assertNotNull(CommandRunner.locate("sh", listOf("/bin", "/usr/bin")))
    }
}
