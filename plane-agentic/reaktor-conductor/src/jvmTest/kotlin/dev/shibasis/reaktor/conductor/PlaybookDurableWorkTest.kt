package dev.shibasis.reaktor.conductor

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import dev.shibasis.reaktor.work.store.ObjectWorkStore
import dev.shibasis.reaktor.work.store.WorkStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class PlaybookDurableWorkTest {
    private val agent = AgentSpec(AgentId("worker"), "Worker", RuntimeKind.Echo, "Answer.")
    private val thread = ThreadDocument(ThreadId("durable"), "Durable", listOf(agent))
    private val protocol = Protocol.Ask(agent.id)

    private class ManualClock(initialMillis: Long = 1_000_000L) : Clock {
        private val current = AtomicLong(initialMillis)
        override fun now(): Instant = Instant.fromEpochMilliseconds(current.get())
        fun advance(duration: Duration) {
            current.addAndGet(duration.inWholeMilliseconds)
        }
    }

    private fun durable(use: suspend (WorkStore) -> Unit) = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
        runBlocking {
            val database = SqliteObjectDatabase(driver, "playbook_work",
                journalStorePrefix = ObjectWorkStore.JOURNAL_PREFIX)
            use(ObjectWorkStore(database))
        }
    }

    private fun persisted(checkpoint: ProtocolCheckpoint): ProtocolCheckpoint =
        ConductorJson.decodeFromString(ProtocolCheckpoint.serializer(),
            ConductorJson.encodeToString(ProtocolCheckpoint.serializer(), checkpoint))

    /** Runs until the turn's result is about to be checkpointed, then exits as an owner would on a crash. */
    private suspend fun interruptedBeforeCheckpoint(
        store: WorkStore,
        runtime: AgentRuntime,
        artifacts: PlaybookArtifactStore? = null,
    ): ProtocolCheckpoint {
        var saved: ProtocolCheckpoint? = null
        assertFailsWith<CancellationException> {
            Conductor(
                mapOf(RuntimeKind.Echo to runtime),
                playbookStore = store,
                artifactStore = artifacts,
            ).run(thread, "Work", protocol, ".",
                onProgress = {
                    if (it.completed.isNotEmpty()) throw CancellationException("Owner exited before the checkpoint")
                    saved = it
                })
        }
        return persisted(assertNotNull(saved)).also {
            assertEquals(1, it.unreportedWork.size)
            assertTrue(it.completed.isEmpty())
        }
    }

    @Test fun aTurnFinishedBeforeItsCheckpointIsReconciledWithoutAskingTheProviderAgain() = durable { store ->
        var calls = 0
        val runtime = EchoRuntime { calls++; "stored answer" }
        val checkpoint = interruptedBeforeCheckpoint(store, runtime)
        var finished: ProtocolCheckpoint? = null
        val resumed = Conductor(mapOf(RuntimeKind.Echo to runtime), playbookStore = store)
            .run(thread, "Work", protocol, ".", resumeFrom = checkpoint, onProgress = { finished = it })
        assertEquals(1, calls)
        assertEquals("stored answer", resumed.answer?.text)
        assertEquals(1, resumed.thread.events.count { it.author is Author.Agent })
        val last = assertNotNull(finished)
        assertTrue(last.unreportedWork.isEmpty())
        assertTrue(last.inFlight.isEmpty())
        assertEquals(1, resumed.thread.events.count { it.kind == EventKind.Prompt })
    }

    @Test fun aTurnInterruptedMidDispatchIsRefusedAndNeverAskedAgain() = durable { store ->
        var calls = 0
        var saved: ProtocolCheckpoint? = null
        assertFails {
            val exiting = EchoRuntime { calls++; throw CancellationException("Owner exited mid-turn") }
            Conductor(mapOf(RuntimeKind.Echo to exiting), playbookStore = store)
                .run(thread, "Work", protocol, ".", onProgress = { saved = it })
        }
        val checkpoint = persisted(assertNotNull(saved))
        val refusal = assertFailsWith<PlaybookWorkUnreported> {
            Conductor(mapOf(RuntimeKind.Echo to EchoRuntime { calls++; "replacement" }), playbookStore = store)
                .run(thread, "Work", protocol, ".", resumeFrom = checkpoint)
        }
        assertEquals(checkpoint.unreportedWork.keys, refusal.runIds)
        assertEquals(1, calls)
    }

    @Test fun aTranscriptTooLargeToStoreIsRefusedRatherThanAskedAgain() = durable { store ->
        var calls = 0
        val runtime = EchoRuntime { calls++; "x".repeat(PlaybookTranscript.RetainedBytes + 1) }
        val checkpoint = interruptedBeforeCheckpoint(store, runtime)
        val workId = checkpoint.unreportedWork.keys.single()
        val inspected = assertNotNull(inspectPlaybookWork(store, thread.id.value, workId))
        assertTrue((inspected.oversizedBytes ?: 0) > PlaybookTranscript.RetainedBytes)
        assertNull(inspected.retainedArtifactRef)
        assertFailsWith<PlaybookWorkUnreported> {
            Conductor(mapOf(RuntimeKind.Echo to runtime), playbookStore = store).run(thread, "Work", protocol, ".",
                resumeFrom = checkpoint)
        }
        assertEquals(1, calls)
    }

    @Test fun oversizedOutputWithArtifactStoreIsReusedWithoutReplayingProvider() = durable { store ->
        val blobs = mutableMapOf<String, String>()
        val artifacts = PlaybookArtifactStore(
            retain = { id, payload ->
                blobs["ref:$id"] = payload
                "ref:$id"
            },
            read = { ref -> blobs[ref] },
        )
        var calls = 0
        val payload = "z".repeat(PlaybookTranscript.RetainedBytes + 256)
        val runtime = EchoRuntime { calls++; payload }
        val checkpoint = interruptedBeforeCheckpoint(store, runtime, artifacts)
        val workId = checkpoint.unreportedWork.keys.single()
        val inspected = assertNotNull(inspectPlaybookWork(store, thread.id.value, workId))
        assertEquals("ref:$workId", inspected.retainedArtifactRef)
        assertTrue((inspected.oversizedBytes ?: 0) > PlaybookTranscript.RetainedBytes)
        val resumed = Conductor(
            mapOf(RuntimeKind.Echo to EchoRuntime { calls++; error("Must not replay") }),
            playbookStore = store,
            artifactStore = artifacts,
        ).run(thread, "Work", protocol, ".", resumeFrom = checkpoint)
        assertEquals(1, calls)
        assertEquals(payload, resumed.answer?.text)
    }

    @Test fun controlledClockBoundaryAt59sSucceedsAndAt60sAnd61sWithoutRenewalFencesCommit() = durable { store ->
        // 59s without heartbeat still owns the 60s lease and commits cleanly.
        val clock59 = ManualClock()
        val ok59 = Conductor(
            mapOf(RuntimeKind.Echo to EchoRuntime {
                clock59.advance(59.seconds)
                "ok-59"
            }),
            playbookStore = store,
            leaseConfig = PlaybookLeaseConfig(clock = clock59, heartbeatWait = { awaitCancellation() }),
        ).run(thread, "Work", protocol, ".", executionPrefix = "clock-59")
        assertEquals("ok-59", ok59.answer?.text)

        // 60s and 61s without renewal expire the lease; commit is fenced and surfaces PlaybookCommitException.
        for (elapsed in listOf(60, 61)) {
            val clock = ManualClock()
            var calls = 0
            val failure = assertFailsWith<PlaybookCommitException> {
                Conductor(
                    mapOf(RuntimeKind.Echo to EchoRuntime {
                        calls++
                        clock.advance(elapsed.seconds)
                        "late-$elapsed"
                    }),
                    playbookStore = store,
                    leaseConfig = PlaybookLeaseConfig(clock = clock, heartbeatWait = { awaitCancellation() }),
                ).run(thread, "Work", protocol, ".", executionPrefix = "clock-$elapsed")
            }
            assertEquals(1, calls)
            assertEquals(PlaybookCommitOutcome.LeaseLost, failure.commitOutcome)
            assertTrue(failure.participantSucceeded)
        }
    }

    @Test fun long180sQuietTurnCommitsWithBoundedLeaseHeartbeatAndCleansUp() = durable { store ->
        val clock = ManualClock()
        val ticks = Channel<Unit>(Channel.UNLIMITED)
        val renewals = AtomicInteger(0)
        val heartExited = CompletableDeferred<Unit>()
        var calls = 0
        val runtime = object : AgentRuntime {
            override val kind = RuntimeKind.Echo
            override fun run(request: AgentRequest) = flow {
                calls++
                emit(AgentEvent.Started(request.agent.id, null))
                // Simulate 12 quiet 15s intervals totaling 180s (3x the 60s lease).
                repeat(12) {
                    clock.advance(15.seconds)
                    ticks.send(Unit)
                    while (renewals.get() < it + 1) delay(1)
                }
                emit(AgentEvent.Finished(request.agent.id, AgentOutcome(request.agent.id, "finished-at-180s", true)))
            }
        }
        val leaseConfig = PlaybookLeaseConfig(
            clock = clock,
            heartbeatInterval = 15.seconds,
            heartbeatWait = {
                try {
                    ticks.receive()
                    renewals.incrementAndGet()
                } catch (cancelled: CancellationException) {
                    heartExited.complete(Unit)
                    throw cancelled
                }
            },
        )
        val result = Conductor(
            mapOf(RuntimeKind.Echo to runtime),
            playbookStore = store,
            leaseConfig = leaseConfig,
        ).run(thread, "Work", protocol, ".", executionPrefix = "long-180s")
        assertEquals(1, calls)
        assertEquals("finished-at-180s", result.answer?.text)
        assertEquals(12, renewals.get())
        withTimeout(2_000) { heartExited.await() }
    }

    @Test fun claimTransferDuringTurnCancelsObsoleteOwnerAndPreventsCommit() = durable { store ->
        val clock = ManualClock()
        val ticks = Channel<Unit>(Channel.UNLIMITED)
        val started = CompletableDeferred<Unit>()
        val bodyCancelled = CompletableDeferred<Unit>()
        val runtime = object : AgentRuntime {
            override val kind = RuntimeKind.Echo
            override fun run(request: AgentRequest) = flow<AgentEvent> {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } catch (cancelled: CancellationException) {
                    bodyCancelled.complete(Unit)
                    throw cancelled
                }
            }
        }
        val execution = "claim-transfer"
        var capturedWorkId: String? = null
        val failure = assertFailsWith<PlaybookCommitException> {
            Conductor(
                mapOf(RuntimeKind.Echo to runtime),
                playbookStore = store,
                leaseConfig = PlaybookLeaseConfig(
                    clock = clock,
                    heartbeatInterval = 15.seconds,
                    heartbeatWait = {
                        ticks.receive()
                    },
                ),
            ).run(
                thread, "Work", protocol, ".",
                executionPrefix = execution,
                onProgress = { progress ->
                    val id = progress.unreportedWork.keys.firstOrNull()
                    if (id != null && capturedWorkId == null) {
                        capturedWorkId = id
                        // Advance past lease expiry so the next heartbeat triggers ClaimLost fencing.
                        clock.advance(65.seconds)
                        ticks.trySend(Unit)
                    }
                },
            )
        }
        assertEquals(PlaybookCommitOutcome.LeaseLost, failure.commitOutcome)
        assertFalse(failure.participantSucceeded)
        withTimeout(2_000) { bodyCancelled.await() }
        assertNotNull(capturedWorkId)
    }

    @Test fun separateExecutionsNeverShareATranscript() = durable { store ->
        val prompts = mutableListOf<String>()
        val runtime = EchoRuntime { prompts += it.executionId.orEmpty(); "answer ${prompts.size}" }
        val first = Conductor(mapOf(RuntimeKind.Echo to runtime), playbookStore = store)
            .run(thread, "Work", protocol, ".", executionPrefix = "run-a")
        val second = Conductor(mapOf(RuntimeKind.Echo to runtime), playbookStore = store)
            .run(thread, "Work", protocol, ".", executionPrefix = "run-b")
        assertEquals(2, prompts.size)
        assertEquals("answer 1", first.answer?.text)
        assertEquals("answer 2", second.answer?.text)
        assertFalse(retainedPlaybookWork(store, "run-c", "root-missing"))
    }

    @Test fun transcriptsRoundTripAndOversizedOnesAreDroppedWhole() {
        val event = ThreadEvent(EventId("e1"), Author.Agent(agent.id), EventKind.Proposal, "kept",
            createdAtEpochMillis = 7)
        assertEquals(event, PlaybookTranscript.of(ThreadEvent.serializer(), event).decode(ThreadEvent.serializer()))
        val large = event.copy(text = "\"".repeat(PlaybookTranscript.RetainedBytes / 2))
        val dropped = PlaybookTranscript.of(ThreadEvent.serializer(), large)
        assertNull(dropped.value)
        assertNull(dropped.decode(ThreadEvent.serializer()))
        assertTrue((dropped.oversizedBytes ?: 0) > PlaybookTranscript.RetainedBytes)
    }
}
