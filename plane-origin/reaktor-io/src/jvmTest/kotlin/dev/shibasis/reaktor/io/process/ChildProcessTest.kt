package dev.shibasis.reaktor.io.process

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ChildProcessTest {
    @Test
    fun bothPipesStreamLineByLineAndTheChildExitsCleanly() = runBlocking {
        ChildProcess(ChildSpec(shell("echo first; echo oops >&2; echo second"))).use { child ->
            child.start()
            val lines = withTimeout(20.seconds) { child.lines().toList() }
            assertEquals(
                listOf("first", "second"),
                lines.filter { it.stream == ChildStream.Out }.map { it.text },
            )
            assertEquals(
                listOf("oops"),
                lines.filter { it.stream == ChildStream.Err }.map { it.text },
            )
            assertTrue(child.await().succeeded)
        }
    }

    @Test
    fun theAllowlistKeepsTheParentEnvironmentOutOfTheChild() = runBlocking {
        val parent = System.getenv()
        val present = parent.keys.filter { it in EnvPolicy.Minimal.names }
        val withheld = parent.keys.filterNot { it in EnvPolicy.Minimal.names }
        assertTrue(present.isNotEmpty(), "this host exports none of ${EnvPolicy.Minimal.names}")
        assertTrue(withheld.isNotEmpty(), "this host exports nothing outside the minimal allowlist")

        val seen = environmentOf(EnvPolicy.Minimal, overrides = mapOf("EXTRA" to "added"))
        assertEquals(present.toSet() + "EXTRA", seen.keys, "only the allowlist and the overrides reach the child")
        assertEquals("added", seen["EXTRA"])
        present.forEach { assertEquals(parent[it], seen[it], "$it passes the allowlist unchanged") }
    }

    @Test
    fun inheritAndEmptyPoliciesAreBothHonoured() = runBlocking {
        assertEquals(System.getenv("PATH"), environmentOf(EnvPolicy.Inherit)["PATH"])
        assertEquals(emptyMap(), environmentOf(EnvPolicy.Empty))
        assertEquals(mapOf("ONLY" to "this"), environmentOf(EnvPolicy.Empty, overrides = mapOf("ONLY" to "this")))
    }

    @Test
    fun stoppingTheChildTakesItsOwnChildrenWithIt() = runBlocking {
        val child = ChildProcess(ChildSpec(shell("sleep 30 & sleep 30"), grace = 500.milliseconds))
        child.start()
        val descendants = withTimeout(20.seconds) {
            var found = child.descendantPids()
            while (found.isEmpty()) {
                delay(25)
                found = child.descendantPids()
            }
            found
        }
        assertTrue(descendants.isNotEmpty(), "the shell should have forked at least one sleep")

        child.stop()

        assertFalse(child.isAlive, "the shell itself is gone")
        val survivors = withTimeout(20.seconds) {
            var alive = descendants.filter { ProcessHandle.of(it).map { handle -> handle.isAlive }.orElse(false) }
            while (alive.isNotEmpty()) {
                delay(25)
                alive = descendants.filter { ProcessHandle.of(it).map { handle -> handle.isAlive }.orElse(false) }
            }
            alive
        }
        assertEquals(emptyList(), survivors, "no descendant outlives the tree kill")
    }

    @Test
    fun aDescendantThatIgnoresTermIsKilledOnceTheGraceRunsOut() = runBlocking {
        val child = ChildProcess(ChildSpec(shell("(trap '' TERM; sleep 30) & wait"), grace = 300.milliseconds))
        child.start()
        val descendants = withTimeout(20.seconds) {
            var found = child.descendantPids()
            while (found.isEmpty()) {
                delay(25)
                found = child.descendantPids()
            }
            found
        }

        child.stop()

        val survivors = withTimeout(20.seconds) {
            var alive = descendants.filter(::alive)
            while (alive.isNotEmpty()) {
                delay(25)
                alive = descendants.filter(::alive)
            }
            alive
        }
        assertEquals(emptyList(), survivors, "a descendant deaf to TERM still dies by KILL")
        assertFalse(child.isAlive)
    }

    @Test
    fun stoppingAChildThatAlreadyExitedIsANoOp() = runBlocking {
        val child = ChildProcess(ChildSpec(shell("true")))
        child.start()
        assertTrue(child.await().succeeded)
        child.stop()
        assertFalse(child.isAlive)
    }

    @Test
    fun awaitWithinStopsAChildThatOverrunsAndReportsItSignalled() = runBlocking {
        ChildProcess(ChildSpec(shell("sleep 30"), grace = 500.milliseconds)).use { child ->
            child.start()
            val exit = child.await(within = 200.milliseconds)
            assertTrue(exit.signalled)
            assertFalse(exit.succeeded)
            assertFalse(child.isAlive)
        }
    }

    @Test
    fun aSpecNeedsACommandAndANonNegativeGrace() {
        assertFailsWith<IllegalArgumentException> { ChildSpec(emptyList()) }
        assertFailsWith<IllegalArgumentException> { ChildSpec(shell("true"), grace = (-1).seconds) }
    }

    @Test
    fun aChildCannotBeStartedTwiceOrUsedBeforeStarting() {
        val child = ChildProcess(ChildSpec(shell("true")))
        assertFailsWith<IllegalStateException> { child.pid }
        child.start()
        assertFailsWith<IllegalStateException> { child.start() }
        child.stop()
    }

    private suspend fun environmentOf(
        policy: EnvPolicy,
        overrides: Map<String, String> = emptyMap(),
    ): Map<String, String> =
        ChildProcess(ChildSpec(listOf("/usr/bin/env"), env = policy, overrides = overrides)).use { child ->
            child.start()
            withTimeout(20.seconds) { child.lines().toList() }
                .filter { it.stream == ChildStream.Out && '=' in it.text }
                .associate { it.text.substringBefore('=') to it.text.substringAfter('=') }
        }

    private fun alive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private fun ChildProcess.descendantPids(): List<Long> =
        ProcessHandle.of(pid).map { handle -> handle.descendants().map { it.pid() }.toList() }.orElse(emptyList())

    private fun shell(script: String): List<String> = listOf("/bin/sh", "-c", script)
}
