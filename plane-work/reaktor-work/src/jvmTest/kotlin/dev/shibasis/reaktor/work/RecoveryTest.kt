package dev.shibasis.reaktor.work

import dev.shibasis.reaktor.graph.Workflow
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.graph.step.input
import dev.shibasis.reaktor.graph.step.step
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.work.definition.Adoption
import dev.shibasis.reaktor.work.definition.Durable
import dev.shibasis.reaktor.work.definition.PlanDescriptor
import dev.shibasis.reaktor.work.definition.StepMigration
import dev.shibasis.reaktor.work.definition.WorkflowPlan
import dev.shibasis.reaktor.work.definition.signal
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.RunState
import dev.shibasis.reaktor.work.run.StepRecord
import dev.shibasis.reaktor.work.store.ConsumerExpired
import dev.shibasis.reaktor.work.store.ConsumerLease
import dev.shibasis.reaktor.work.store.ObjectWorkStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class RecoveryTest {
    @Test
    fun livePolicyVersionsPinByBothDigestsAndRejectAmbiguousLegacyRows() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val old = host.graph.Node { OriginalPlan(it) }
                val run = host.work.start(old, "first", "old")
                val first = checkNotNull(run.record())
                assertEquals(WorkflowPlan(old).descriptor, host.work.currentPlan(first.workflow))
                val latest = host.graph.Node { OriginalPlan(it, "new policy", version = 10) }
                val current = host.work.start(latest, "second", "new")
                assertEquals(WorkflowPlan(latest).descriptor, host.work.currentPlan(first.workflow))
                assertIs<Adoption.Pinned>(host.work.adoption(first))
                assertIs<Adoption.Same>(host.work.adoption(checkNotNull(current.record())))
                assertIs<Adoption.Quarantine>(host.work.adoption(first.copy(policyDigest = null)))
                assertFailsWith<IllegalArgumentException> { run.signal(latest.ready, true) }
                assertTrue(run.signal(old.ready, true))
                assertTrue(current.signal(latest.ready, true))
                host.work.drain()
                assertEquals("original first", run.result())
                assertEquals("original second", current.result())
            }
        }
    }

    @Test
    fun twoHopSignalCommitsTheFinalShapeWithoutReplayingEffects() = runTest {
        EvolutionStorage().use { storage ->
            val original = storage.waiting()
            EvolutionHost(storage).use { host ->
                val middle = host.graph.Node { RevisedPlan(it, original) }
                val latest = host.graph.Node { PublishedPlan(it, WorkflowPlan(middle).descriptor) }
                val run = host.work.run(latest, "pending")
                val before = checkNotNull(run.record())
                val route = assertIs<Adoption.Migrate>(host.work.adoption(before))
                assertEquals(original, route.migration.from)
                assertEquals(mapOf("prepare" to "build", "ready" to "release"), route.migration.renames)
                assertTrue(run.signal(latest.release, true))
                assertFalse(run.signal(latest.release, false))
                val after = checkNotNull(run.record())
                assertEquals(before.revision + 1, after.revision)
                assertEquals(WorkflowPlan(latest).digest, after.digest)
                assertEquals("prepare", after.step("build").effectPath)
                assertEquals(mapOf("release" to "true"), after.signals)
                host.work.drain()
                assertEquals("original value", run.result())
                assertEquals(0, middle.calls)
                assertEquals(0, latest.calls)
            }
        }
    }

    @Test
    fun migrationRefusesInflightWorkPathCollisionsAndInvalidIntermediateValues() = runTest {
        EvolutionStorage().use { storage ->
            val original = storage.waiting()
            EvolutionHost(storage).use { host ->
                val middle = host.graph.Node { RevisedPlan(it, original) }
                host.graph.Node { PublishedPlan(it, WorkflowPlan(middle).descriptor) }
                val before = checkNotNull(storage.store.get(host.work.scope, "pending"))
                val active = before.step("prepare").copy(state = StepState.Running)
                val bad = before.step("prepare").copy(result = "{}")
                for (extra in listOf("prepare" to active, "prepare" to bad, "stage" to StepRecord())) {
                    assertIs<Adoption.Quarantine>(host.work.adoption(before.copy(steps = before.steps + extra)))
                }
                assertIs<Adoption.Quarantine>(host.work.adoption(before.copy(signals = mapOf("ready" to "{}"))))
                assertEquals(before, storage.store.get(host.work.scope, "pending"))
            }
        }
    }

    @Test
    fun restoredPolicyCompatibilityResumesOnlyTheObservedQuarantine() = runTest {
        EvolutionStorage().use { storage ->
            val from = EvolutionHost(storage).use { host ->
                val old = host.graph.Node { OriginalPlan(it) }
                host.work.start(old, "value", "pending")
                WorkflowPlan(old).descriptor
            }
            val blocked = EvolutionHost(storage).use { host ->
                host.graph.Node { OriginalPlan(it, "changed") }
                host.work.drain()
                val stored = checkNotNull(storage.store.get(host.work.scope, "pending"))
                assertEquals(RunState.Quarantined, stored.state)
                assertNull(stored.nextWakeAtMillis)
                assertFalse(host.work.recover(stored.id, stored.revision))
                stored
            }
            EvolutionHost(storage).use { host ->
                val fixed = host.graph.Node { OriginalPlan(it, "changed", setOf(from)) }
                assertFalse(host.work.recover(blocked.id, blocked.revision - 1))
                assertTrue(host.work.recover(blocked.id, blocked.revision))
                assertFalse(host.work.recover(blocked.id, blocked.revision))
                val run = host.work.run(fixed, blocked.id)
                assertTrue(run.signal(fixed.ready, true))
                host.work.drain()
                assertEquals("original value", run.result())
                assertEquals(WorkflowPlan(fixed).descriptor.policyDigest, run.record()?.policyDigest)
            }
        }
    }

    @Test
    fun durableLeaseRecoveryRequiresTheExpiredCursorAndSurvivesPruning() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val scope = host.work.scope
                val store = storage.store
                val stale = store.events(scope, "reader", ConsumerLease(50))
                val greeting = host.graph.Node { Greeting(it) }
                host.work.start(greeting, "first", "old")
                host.work.drain()
                storage.clock.advance(50.milliseconds)
                assertTrue(store.acknowledge(store.events(scope, "sweeper")))
                assertTrue(store.history(scope, 0, 64).isEmpty())
                val expired = assertFailsWith<ConsumerExpired> { store.events(scope, "reader") }
                assertFailsWith<IllegalArgumentException> {
                    store.recoverConsumer(scope, expired, ConsumerLease(durable = false)) {}
                }
                val restored = mutableListOf<String>()
                assertTrue(store.recoverConsumer(scope, expired) { page -> restored += page.runs.map { it.id } })
                assertEquals(listOf("old"), restored)
                assertFalse(store.recoverConsumer(scope, expired) { error("Stale rebuild") })
                assertFailsWith<ConsumerExpired> { store.acknowledge(stale) }
                assertEquals("old", store.page(scope, null, 1).runs.single().id)
                host.work.start(greeting, "second", "new")
                val batch = store.events(scope, "reader")
                assertEquals("new", batch.events.single().id)
                assertTrue(store.acknowledge(batch))
            }
        }
    }

    @Test
    fun interruptedSnapshotCannotSilentlyBecomeALiveCursor() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val scope = host.work.scope
                val store = storage.store
                val lease = ConsumerLease(50)
                store.events(scope, "reader", lease)
                storage.clock.advance(50.milliseconds)
                val expired = assertFailsWith<ConsumerExpired> { store.events(scope, "reader") }
                assertFailsWith<IllegalStateException> {
                    store.recoverConsumer(scope, expired, lease) { error("Snapshot interrupted") }
                }
                val reopened = ObjectWorkStore(storage.database, clock = storage.clock)
                assertFailsWith<IllegalStateException> { reopened.events(scope, "reader") }
                storage.clock.advance(50.milliseconds)
                val retry = assertFailsWith<ConsumerExpired> { reopened.events(scope, "reader") }
                assertTrue(retry.cursor.rebuilding)
                assertTrue(reopened.recoverConsumer(scope, retry) { assertTrue(it.runs.isEmpty()) })
                assertFalse(reopened.events(scope, "reader").cursor.rebuilding)
            }
        }
    }

    @Test
    fun unreadableAndMiskeyedRunsStayVisibleAndRepairRestoresTheWake() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val scope = host.work.scope
                val store = storage.store
                val name = "${ObjectWorkStore.JOURNAL_PREFIX}runs:${scope.key}"
                val greeting = host.graph.Node { Greeting(it) }
                val original = checkNotNull(host.work.start(greeting, "bad", "a").record())
                storage.database.put(name, "a", "broken", String.serializer())
                storage.database.put(name, "b", original.copy(id = "wrong"), RunRecord.serializer())
                val healthy = host.work.start(greeting, "good", "c")
                assertEquals(listOf("a", "b"), store.page(scope, null, 1).unreadableIds)
                assertEquals(listOf("a", "b"), store.recoverIndex(scope))
                assertEquals(listOf("c"), store.due(scope, storage.clock.millis, 1).map { it.id })
                val unreadable = store.history(scope, 0, 64).filter { it.unreadable }
                assertEquals(listOf("a", "b"), unreadable.map { it.id })
                host.work.drain()
                assertEquals("Hello, GOOD", healthy.result())
                assertNull(store.nextWake(scope))
                storage.database.put(name, "a", original, RunRecord.serializer())
                host.work.drain()
                assertEquals("Hello, BAD", host.work.run(greeting, "a").result())
                assertEquals(listOf("b"), store.recoverIndex(scope))
            }
        }
    }

    @Test
    fun acknowledgementCannotPruneWorkBeforeTheFirstProjection() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val scope = host.work.scope
                val store = storage.store
                val now = storage.clock.millis
                store.admit(RunRecord(scope, "run", "test", "shape", "{}", now))
                storage.clock.advance(20.milliseconds)
                assertTrue(store.acknowledge(store.events(scope, "early")))
                assertEquals("run", store.history(scope, 0, 1).single().id)
                assertEquals(now, store.nextWake(scope))
                assertTrue(store.history(scope, 0, 1).isEmpty())
                assertEquals("run", store.due(scope, now, 1).single().id)
            }
        }
    }

    @Test
    fun indexedRecoveryHandlesLostKeysStaleDeadlinesAndJournalPageBoundaries() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val scope = host.work.scope
                val store = storage.store
                val now = storage.clock.millis
                val first = RunRecord(scope, "a", "test", "shape", "{}", now, nextWakeAtMillis = -1)
                store.admit(first)
                assertEquals(-1L, store.nextWake(scope))
                assertTrue(store.replace(first, first.copy(revision = 2, nextWakeAtMillis = now + 1)))
                repeat(257) { index -> store.admit(first.copy(id = "run-$index", nextWakeAtMillis = now)) }
                assertEquals(now, store.nextWake(scope))
                assertEquals(256, store.due(scope, now, 256).size)
                storage.clock.advance(20.milliseconds)
                val name = "${ObjectWorkStore.JOURNAL_PREFIX}runs:${scope.key}"
                storage.database.pruneChanges(name, Long.MAX_VALUE - 1, now + 1)
                assertTrue(store.history(scope, 0, 1).isEmpty())
                storage.database.clear("__reaktor_work_due_by_time:${scope.key}")
                val reopened = ObjectWorkStore(storage.database, clock = storage.clock)
                assertEquals(now, reopened.nextWake(scope))
                assertTrue(reopened.due(scope, now - 1, 1).isEmpty())
                assertEquals(listOf("run-0", "run-1"), reopened.due(scope, now, 2).map { it.id })
            }
        }
    }
}

private suspend fun EvolutionStorage.waiting(): PlanDescriptor = EvolutionHost(this).use { host ->
    val old = host.graph.Node { OriginalPlan(it) }
    host.work.start(old, "value", "pending")
    host.work.drain()
    WorkflowPlan(old).descriptor
}

private class PublishedPlan(graph: Graph, from: PlanDescriptor) :
    Workflow(graph, "test.evolution", "Published"), Durable<String, String> {
    override val version = 10
    override val stepMigrations = listOf(StepMigration(from, mapOf("stage" to "build", "approval" to "release")))
    override val input by input<String>()
    var calls = 0
    val build by step(input, effect = Effect.ReadOnly) {
        calls++
        "latest $it"
    }
    val release by signal<Boolean>()
    val publish by step(build, release, effect = Effect.ReadOnly) { prepared, _ -> prepared }
    override val output = publish
}
