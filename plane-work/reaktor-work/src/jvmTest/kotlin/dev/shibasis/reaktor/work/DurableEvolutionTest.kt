package dev.shibasis.reaktor.work

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import dev.shibasis.reaktor.db.core.TimestampProvider
import dev.shibasis.reaktor.graph.Workflow
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.graph.step.input
import dev.shibasis.reaktor.graph.step.step
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.work.definition.Adoption
import dev.shibasis.reaktor.work.definition.Durable
import dev.shibasis.reaktor.work.definition.PlanDescriptor
import dev.shibasis.reaktor.work.definition.PlanVersions
import dev.shibasis.reaktor.work.definition.StepMigration
import dev.shibasis.reaktor.work.definition.WorkflowPlan
import dev.shibasis.reaktor.work.definition.heartbeat
import dev.shibasis.reaktor.work.definition.signal
import dev.shibasis.reaktor.work.execution.Delivery
import dev.shibasis.reaktor.work.execution.EffectAction
import dev.shibasis.reaktor.work.execution.RecordedSteps
import dev.shibasis.reaktor.work.execution.Replay
import dev.shibasis.reaktor.work.execution.WorkScheduler
import dev.shibasis.reaktor.work.execution.effectKey
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.RunState
import dev.shibasis.reaktor.work.run.WorkScope
import dev.shibasis.reaktor.work.store.ConsumerExpired
import dev.shibasis.reaktor.work.store.ConsumerLease
import dev.shibasis.reaktor.work.store.ConsumerLife
import dev.shibasis.reaktor.work.store.JournalCursor
import dev.shibasis.reaktor.work.store.ObjectWorkStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import org.koin.dsl.koinApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DurableEvolutionTest {
    @Test
    fun bothShapesExecuteSideBySide() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val old = host.graph.Node { OriginalPlan(it) }
                val replacement = host.graph.Node { RevisedPlan(it, WorkflowPlan(old).descriptor) }
                val oldRun = host.work.start(old, "old", "old")
                val newRun = host.work.start(replacement, "new", "new")
                host.work.drain()
                assertEquals(2, host.work.planDescriptors().size)
                assertIs<Adoption.Pinned>(host.work.adoption(checkNotNull(oldRun.record())))
                assertIs<Adoption.Same>(host.work.adoption(checkNotNull(newRun.record())))
                assertTrue(oldRun.signal(old.ready, true))
                assertTrue(newRun.signal(replacement.approval, true))
                host.work.drain()
                assertEquals("original old", oldRun.result())
                assertEquals("revised new", newRun.result())
            }
        }
    }

    @Test
    fun migrationRenamesStepsAndSignalsWithoutRepeatingCompletedEffects() = runTest {
        EvolutionStorage().use { storage ->
            val from = EvolutionHost(storage).use { host ->
                val old = host.graph.Node { OriginalPlan(it) }
                host.work.start(old, "value", "waiting")
                host.work.drain()
                WorkflowPlan(old).descriptor
            }
            EvolutionHost(storage).use { host ->
                val revised = host.graph.Node { RevisedPlan(it, from) }
                val run = host.work.run(revised, "waiting")
                val before = checkNotNull(run.record())
                assertEquals(RunState.Waiting, before.state)
                assertIs<Adoption.Migrate>(host.work.adoption(before))
                assertTrue(run.signal(revised.approval, true))
                host.work.drain()
                val migrated = checkNotNull(run.record())
                assertEquals("original value", run.result())
                assertEquals(0, revised.calls)
                assertEquals(from.id, migrated.workflow)
                assertEquals(WorkflowPlan(revised).descriptor.policyDigest, migrated.policyDigest)
                assertEquals("prepare", migrated.step("stage").effectPath)
                assertEquals(before.step("prepare").result, migrated.step("stage").result)
                assertTrue("approval" in migrated.signals)
            }
        }
    }

    @Test
    fun currentPlanUsesTheHighestNumericVersionInAnyDeclarationOrder() {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val first = WorkflowPlan(OriginalPlan(host.graph))
                val second = WorkflowPlan(RevisedPlan(host.graph, first.descriptor))
                val latest = WorkflowPlan(FinalPlan(host.graph))
                val unsorted = listOf(latest, first, second)
                assertEquals(latest, PlanVersions(unsorted).current[first.id])
                assertEquals(latest, PlanVersions(unsorted.reversed()).current[first.id])
            }
        }
    }

    @Test
    fun policyChangesNeedAnExplicitCompatibilityDeclaration() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val old = host.graph.Node { OriginalPlan(it) }
                val first = WorkflowPlan(old)
                val changed = WorkflowPlan(OriginalPlan(host.graph, policyVersion = "changed"))
                val compatible = WorkflowPlan(OriginalPlan(host.graph, "changed", setOf(first.descriptor)))
                val record = RunRecord(
                    host.work.scope, "policy", first.id, first.digest, "\"input\"", 1,
                    policyDigest = first.descriptor.policyDigest
                )
                assertEquals(first.digest, changed.digest)
                assertNotEquals(first.descriptor.policyDigest, changed.descriptor.policyDigest)
                assertIs<Adoption.Quarantine>(PlanVersions(listOf(changed)).resolve(record))
                assertIs<Adoption.Compatible>(PlanVersions(listOf(compatible)).resolve(record))
            }
        }
    }

    @Test
    fun expiredAndBestEffortConsumersDoNotKeepTheJournal() = runTest {
        ConsumerLife.assertValid()
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val store = storage.store
                val stalled = store.events(host.work.scope, "stalled", ConsumerLease(leaseMillis = 50))
                store.events(host.work.scope, "best-effort", ConsumerLease(leaseMillis = 5_000, durable = false))
                val greeting = host.graph.Node { Greeting(it) }
                host.work.start(greeting, "name", "greeting")
                host.work.drain()
                assertTrue(store.history(host.work.scope, 0, 256).size > 1)
                storage.clock.advance(60.milliseconds)
                assertFailsWith<ConsumerExpired> { store.acknowledge(stalled) }
                assertFailsWith<ConsumerExpired> { store.events(host.work.scope, "stalled") }
                val drained = store.events(host.work.scope, "active", ConsumerLease(leaseMillis = 5_000), limit = 256)
                assertTrue(drained.events.isNotEmpty())
                assertTrue(store.acknowledge(drained))
                assertTrue(store.history(host.work.scope, 0, 256).isEmpty())
            }
        }
    }

    @Test
    fun aHeartbeatRenewsTheFenceAndUndoUsesItsOwnEffectKey() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val workflow = host.graph.Node { BeatingPlan(it) }
                val run = host.work.start(workflow, Unit, "effect")
                val active = launch { host.work.drain() }
                workflow.claimed.await()
                val initial = checkNotNull(run.record()).step("write")
                storage.clock.advance(1.seconds)
                workflow.pulse.complete(Unit)
                workflow.renewed.await()
                val renewed = checkNotNull(run.record()).step("write")
                assertEquals(initial.fence, renewed.fence)
                assertEquals(checkNotNull(initial.leaseUntilMillis) + 1_000, renewed.leaseUntilMillis)
                assertEquals("prepared", renewed.checkpoint)
                workflow.finish.complete(Unit)
                active.join()
                assertTrue(run.cancel())
                host.work.drain()
                assertEquals(StepState.Undone, run.record()?.step("write")?.state)
                val first = effectKey(host.work.scope, run.id, "write", initial, EffectAction.Forward)
                val retry =
                    effectKey(host.work.scope, run.id, "write", initial.copy(effectEpoch = 1), EffectAction.Forward)
                assertEquals(first, workflow.writes.single())
                assertNotEquals(first, retry)
                assertNotEquals(first, workflow.undos.single())
                assertNotEquals(retry, workflow.undos.single())
                val legacy = initial.copy(effectPath = "write\u0000Undo\u0000" + "0")
                assertNotEquals(
                    effectKey(host.work.scope, run.id, "write", legacy, EffectAction.Forward),
                    workflow.undos.single(),
                )
            }
        }
    }

    @Test
    fun replayResolvesMigrationAdoptionBeforeRunningAndQuarantinesIncompatiblePlans() = runTest {
        EvolutionStorage().use { storage ->
            val before = EvolutionHost(storage).use { host ->
                val old = host.graph.Node { OriginalPlan(it) }
                host.work.start(old, "replay", "migrated")
                host.work.drain()
                WorkflowPlan(old).descriptor to checkNotNull(host.work.run(old, "migrated").record())
            }
            val (from, snapshot) = before
            EvolutionHost(storage).use { host ->
                val revised = host.graph.Node { RevisedPlan(it, from) }
                val versions = PlanVersions(listOf(WorkflowPlan(revised)))
                val steps = SingleDeliverySteps(Delivery.Signal("approval", "true"))
                val mirrored = mutableListOf<RunRecord>()
                val replayed = Replay(versions, steps, storage.clock, { mirrored += it }, snapshot).run()
                assertEquals(RunState.Succeeded, replayed.state)
                assertEquals("\"original replay\"", replayed.step("publish").result)
                assertEquals(0, revised.calls)
                assertEquals("prepare", replayed.step("stage").effectPath)
                assertTrue(mirrored.isNotEmpty())

                val incompatible = PlanVersions(listOf(WorkflowPlan(FinalPlan(host.graph))))
                val quarantined = Replay(incompatible, SingleDeliverySteps(null), storage.clock, {}, snapshot).run()
                assertEquals(RunState.Quarantined, quarantined.state)
            }
        }
    }

    @Test
    fun pruningSweepsDeadBestEffortConsumersAndUsesIntegerVersionCas() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val store = storage.store
                val scope = host.work.scope
                val cursorStore = "__reaktor_work_cursors:${scope.key}"
                store.events(scope, "ephemeral", ConsumerLease(leaseMillis = 50, durable = false))
                store.events(scope, "durable-stalled", ConsumerLease(leaseMillis = 50, durable = true))
                val greeting = host.graph.Node { Greeting(it) }
                host.work.start(greeting, "world", "run-cas")
                host.work.drain()
                val versionBefore = checkNotNull(
                    storage.database.getVersioned(
                        "${ObjectWorkStore.JOURNAL_PREFIX}runs:${scope.key}",
                        "run-cas",
                        RunRecord::class,
                        RunRecord.serializer(),
                    ),
                ).version
                assertTrue(versionBefore >= 1L)

                storage.clock.advance(60.milliseconds)
                val firstBatch = store.events(scope, "active", ConsumerLease(leaseMillis = 5_000), limit = 256)
                val concurrentBatch = store.events(scope, "active", ConsumerLease(leaseMillis = 5_000), limit = 256)
                assertFalse(store.acknowledge(firstBatch), "Integer version CAS must reject stale consumer batch")
                assertTrue(store.acknowledge(concurrentBatch))

                assertNull(
                    storage.database.get(cursorStore, "ephemeral", JournalCursor::class, JournalCursor.serializer()),
                )
                assertNotNull(
                    storage.database.get(
                        cursorStore,
                        "durable-stalled",
                        JournalCursor::class,
                        JournalCursor.serializer(),
                    ),
                )
                assertFailsWith<ConsumerExpired> { store.events(scope, "durable-stalled") }
            }
        }
    }
}

private class SingleDeliverySteps(private val delivery: Delivery?) : RecordedSteps {
    private var delivered = false

    override suspend fun <T> record(
        name: String,
        serializer: KSerializer<T>,
        limitMillis: Long,
        produce: suspend () -> T,
    ): T = produce()

    override suspend fun delivery(name: String, untilMillis: Long): Delivery? {
        if (delivered) return null
        delivered = true
        return delivery
    }
}

internal class OriginalPlan(
    graph: Graph,
    override val policyVersion: String = "original",
    override val compatiblePlans: Set<PlanDescriptor> = emptySet(),
    override val version: Int = 1,
) : Workflow(graph, "test.evolution", "Original"), Durable<String, String> {
    override val input by input<String>()
    val prepare by step(input, effect = Effect.ReadOnly) { "original $it" }
    val ready by signal<Boolean>()
    val publish by step(prepare, ready, effect = Effect.ReadOnly) { prepared, _ -> prepared }
    override val output = publish
}

internal class RevisedPlan(graph: Graph, from: PlanDescriptor) :
    Workflow(graph, "test.evolution", "Revised"), Durable<String, String> {
    override val version = 2
    override val stepMigrations = listOf(StepMigration(from, mapOf("prepare" to "stage", "ready" to "approval")))
    override val input by input<String>()
    var calls = 0
    val stage by step(input, effect = Effect.ReadOnly) {
        calls++
        "revised $it"
    }
    val approval by signal<Boolean>()
    val publish by step(stage, approval, effect = Effect.ReadOnly) { prepared, _ -> prepared }
    override val output = publish
}

private class FinalPlan(graph: Graph) : Workflow(graph, "test.evolution", "Final"), Durable<String, String> {
    override val version = 10
    override val input by input<String>()
    override val output by step(input, effect = Effect.ReadOnly) { it }
}

private class BeatingPlan(graph: Graph) : Workflow(graph, "test.heartbeat", "Heartbeat"), Durable<Unit, Boolean> {
    override val input by input<Unit>()
    val claimed = CompletableDeferred<Unit>()
    val pulse = CompletableDeferred<Unit>()
    val renewed = CompletableDeferred<Unit>()
    val finish = CompletableDeferred<Unit>()
    val writes = mutableListOf<String>()
    val undos = mutableListOf<String>()
    val write by step(input, effect = Effect.ProductionReversibleWrite, undo = { undos += effectKey }) {
        writes += effectKey
        checkpoint("prepared")
        claimed.complete(Unit)
        pulse.await()
        heartbeat()
        renewed.complete(Unit)
        finish.await()
        true
    }
    val confirmed by signal<Boolean>()
    val result by step(write, confirmed, effect = Effect.ReadOnly) { _, confirmation -> confirmation }
    override val output = result
}

internal class EvolutionStorage : AutoCloseable {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
    val clock = TestClock()
    val database = SqliteObjectDatabase(
        driver, "evolution",
        timestampProvider = object : TimestampProvider {
            override fun getTimestamp() = clock.millis
        },
        journalStorePrefix = ObjectWorkStore.JOURNAL_PREFIX,
    )
    val store = ObjectWorkStore(database, retention = 10.milliseconds, clock = clock)
    override fun close() = driver.close()
}

internal class EvolutionHost(storage: EvolutionStorage) : AutoCloseable {
    private val koin = koinApplication {}
    private val auth = AuthContext(
        PrincipalRef("runner", PrincipalKind.SERVICE), appId = "app",
        tenantId = "tenant", audience = "app", method = AuthMethod.SERVICE_CREDENTIAL
    )
    val graph = Graph(dependencyAdapter = KoinDependencyAdapter(koin))
    val work = graph.Node {
        Work(
            it, WorkScope.from("evolution", auth), storage.store,
            WorkScheduler { _, _ -> }, { auth }, "host", storage.clock
        )
    }
    override fun close() {
        graph.close()
        koin.close()
    }
}
