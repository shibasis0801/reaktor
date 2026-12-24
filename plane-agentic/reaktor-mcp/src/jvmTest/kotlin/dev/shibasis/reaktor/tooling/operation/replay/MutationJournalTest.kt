package dev.shibasis.reaktor.tooling.operation.replay

import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.tooling.operation.CallReplays
import dev.shibasis.reaktor.tooling.operation.CallReplays.Reservation
import dev.shibasis.reaktor.tooling.operation.Outcome
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class MutationJournalTest {
    private val key = CallReplays.Key(CallCaller("codex", "run", "codex:one"), "r1")

    @Test
    fun restartReconcilesOrphansAndReplaysTerminalAnswersWithoutRedispatch() = runBlocking {
        val root = Files.createTempDirectory("mutation-claims")
        try {
            val original = CallReplays(1, root)
            val successor = CallReplays(1, root)
            assertIs<Reservation.Owned>(original.reserve(key, "a"))
            assertIs<Reservation.Owned>(successor.reserve(key, "a"))
            assertNull(original.begin(key))
            assertEquals("outcome-unknown", assertIs<Outcome.Failed>(successor.begin(key)).code)
            val interrupted = assertIs<Reservation.Replayed>(CallReplays(1, root).reserve(key, "a"))
            assertEquals("outcome-unknown", assertIs<Outcome.Failed>(interrupted.outcome.await()).code)
            val result = Outcome.Completed(JsonPrimitive("done"))
            original.complete(key, result)
            val recovered = CallReplays(1, root)
            assertEquals(result, assertIs<Reservation.Replayed>(recovered.reserve(key, "a")).outcome.await())
            val conflict = assertIs<Reservation.Replayed>(recovered.reserve(key, "b"))
            assertEquals("invalid-arguments", assertIs<Outcome.Failed>(conflict.outcome.await()).code)
            val other = key.copy(caller = key.caller.copy(runId = "another"))
            assertIs<Reservation.Owned>(recovered.reserve(other, "a"))
            Unit
        } finally {
            root.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun cancellationBeforeDispatchIsRetryableAndAfterDispatchIsUncertain() = runBlocking {
        val root = Files.createTempDirectory("mutation-claims")
        try {
            val calls = CallReplays(1, root)
            val failure = MutationJournal.uncertain("Interrupted.")
            assertIs<Reservation.Owned>(calls.reserve(key, "a"))
            calls.interrupt(key, failure)
            assertIs<Reservation.Owned>(calls.reserve(key, "a"))
            val waiter = assertIs<Reservation.Replayed>(calls.reserve(key, "a"))
            assertNull(calls.begin(key))
            calls.interrupt(key, failure)
            assertEquals(failure, waiter.outcome.await())
            val restored = CallReplays(1, root)
            assertEquals(failure, assertIs<Reservation.Replayed>(restored.reserve(key, "a")).outcome.await())
        } finally {
            root.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun unreadableClaimCannotBecomeAnInvitationToDispatchAgain() = runBlocking {
        val root = Files.createTempDirectory("mutation-claims")
        try {
            assertNull(MutationJournal(root).claim(key, "a"))
            val record = root.toFile().walk().single { it.isFile }
            record.writeText("{")
            val reservation = CallReplays(1, root).reserve(key, "a")
            val previous = assertIs<Reservation.Replayed>(reservation).outcome.await()
            assertEquals("outcome-unknown", assertIs<Outcome.Failed>(previous).code)
            assertEquals("{", record.readText())
        } finally {
            root.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun sensitiveTerminalResultsAreOmittedAndTheClaimSurvives() = runBlocking {
        val root = Files.createTempDirectory("mutation-claims")
        try {
            val journal = MutationJournal(root)
            assertNull(journal.claim(key, "a"))
            journal.publish(key, "a", Outcome.Completed(buildJsonObject { put("secret", "never-persist") }))
            assertFalse(root.toFile().walk().any { it.isFile && "never-persist" in it.readText() })
            assertEquals("outcome-unknown", assertIs<Outcome.Failed>(MutationJournal(root).lookup(key, "a")).code)
        } finally {
            root.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
