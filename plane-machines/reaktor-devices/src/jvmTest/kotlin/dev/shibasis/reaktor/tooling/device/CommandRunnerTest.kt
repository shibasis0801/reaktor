package dev.shibasis.reaktor.tooling.device

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommandRunnerTest {
    private val temporary = File(System.getProperty("java.io.tmpdir"))

    @Test
    fun aCommandThatSucceedsHandsBackWhatItPrinted() = runBlocking<Unit> {
        val result = CommandRunner.run(listOf("echo", "hello"))
        assertEquals(CommandRunner.Result(0, "hello\n", ""), result)
        assertTrue(result.succeeded)
        assertEquals("hello\n", result.requireSuccess("echo"))
    }

    @Test
    fun errorOutputArrivesWithTheOutputAndNamesAFailedCommand() = runBlocking<Unit> {
        val result = CommandRunner.run(listOf("sh", "-c", "printf 'no such device' >&2; exit 3"))
        assertEquals(CommandRunner.Result(3, "no such device", ""), result)
        assertFalse(result.succeeded)
        val failure = assertFailsWith<IllegalArgumentException> { result.requireSuccess("simctl list") }
        assertEquals("simctl list failed (exit 3): no such device", failure.message)
    }

    @Test
    fun aCommandRunsInTheDirectoryItIsGiven() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("command-runner").toFile()
        try {
            val printed = CommandRunner.run(listOf("pwd"), directory = folder).requireSuccess("pwd").trim()
            assertEquals(folder.canonicalPath, File(printed).canonicalPath)
        } finally {
            folder.deleteTreeSafely(within = temporary)
        }
    }

    @Test
    fun aGivenEnvironmentReplacesTheInheritedOne() = runBlocking<Unit> {
        val printed = CommandRunner.run(listOf("/usr/bin/env"), environment = mapOf("REAKTOR_ONLY" to "this"))
            .requireSuccess("env").lines()
        assertTrue("REAKTOR_ONLY=this" in printed)
        assertTrue(printed.none { it.startsWith("PATH=") || it.startsWith("HOME=") })
    }

    @Test
    fun aCommandThatOutlivesItsTimeoutIsStoppedAndReported() = runBlocking<Unit> {
        val started = System.nanoTime()
        val failure = runCatching { CommandRunner.run(listOf("sleep", "30"), timeoutSeconds = 1) }.exceptionOrNull()
        assertEquals("sleep timed out after 1s", assertIs<IllegalStateException>(failure).message)
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(20))
    }

    @Test
    fun cancellingARunStopsTheProcessAndItsChild() = runBlocking {
        val folder = Files.createTempDirectory("command-cancellation").toFile()
        try {
            val pids = File(folder, "pids")
            val run = launch {
                CommandRunner.run(listOf("sh", "-c", "sleep 60 & printf '%s %s\\n' \"\$\$\" \"\$!\" > \"\$1\"; wait", "test", pids.path))
            }
            fun recordedPids(): List<Long> = pids.takeIf { it.isFile }
                ?.readText()?.takeIf { it.endsWith('\n') }?.trim()?.split(" ")?.map(String::toLong).orEmpty()
            val handles = withTimeout(5_000) {
                var observed = recordedPids()
                while (observed.size != 2) {
                    delay(10)
                    observed = recordedPids()
                }
                observed.map { ProcessHandle.of(it).orElseThrow() }
            }
            run.cancelAndJoin()
            withTimeout(5_000) {
                while (handles.any { it.isAlive }) delay(10)
            }
        } finally {
            folder.deleteTreeSafely(within = temporary)
        }
    }

    @Test
    fun locateFindsTheFirstExecutableFileOfThatNameAlongTheDirectories() {
        val root = Files.createTempDirectory("command-runner-locate").toFile()
        try {
            val empty = File(root, "empty").apply { mkdirs() }
            val plain = File(root, "plain").apply { mkdirs() }
            File(plain, "tool").writeText("#!/bin/sh\n")
            val folder = File(root, "folder").apply { mkdirs() }
            File(folder, "tool").mkdirs()
            val first = File(root, "first").apply { mkdirs() }
            val firstTool = File(first, "tool").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
            val second = File(root, "second").apply { mkdirs() }
            File(second, "tool").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
            val directories = listOf("", " ", empty.path, plain.path, folder.path, first.path, second.path)
            assertEquals(firstTool.absolutePath, CommandRunner.locate("tool", directories))
            assertNull(CommandRunner.locate("tool", listOf(empty.path, plain.path, folder.path)))
            assertNull(CommandRunner.locate("missing", directories))
            assertNull(CommandRunner.locate("tool", emptyList()))
        } finally {
            root.deleteTreeSafely(within = temporary)
        }
    }

    @Test
    fun locateSearchesThePathByDefault() {
        val shell = assertNotNull(CommandRunner.locate("sh"))
        assertTrue(File(shell).canExecute())
    }
}
