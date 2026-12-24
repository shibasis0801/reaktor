package dev.shibasis.reaktor.work

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.AuthRequirement
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.graph.Workflow
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.graph.step.input
import dev.shibasis.reaktor.graph.step.step
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.work.definition.Durable
import dev.shibasis.reaktor.work.definition.WorkflowPlan
import dev.shibasis.reaktor.work.definition.call
import dev.shibasis.reaktor.work.definition.each
import dev.shibasis.reaktor.work.definition.heartbeat
import dev.shibasis.reaktor.work.definition.signal
import dev.shibasis.reaktor.work.execution.PARALLELISM
import dev.shibasis.reaktor.work.execution.advance
import dev.shibasis.reaktor.work.execution.hostPermits
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.RunState
import dev.shibasis.reaktor.work.store.ObjectWorkStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ExecutionRecoveryTest {
    @Test
    fun concurrentRequestsAndDrainSharePermitsAndCancellationReturnsThem() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val slow = host.graph.Node { Slow(it) }
                val requests = List(PARALLELISM) { index ->
                    launch { host.work.execute(slow, Unit, "held-$index") }
                }
                runCurrent()
                assertEquals(0, hostPermits.availablePermits)
                val deferred = host.work.start(slow, Unit, "deferred")
                assertEquals(0, host.work.drain().steps)
                assertEquals(StepState.Pending, deferred.record()?.step("work")?.state)
                requests.first().cancelAndJoin()
                assertEquals(1, hostPermits.availablePermits)
                slow.gate.complete(Unit)
                requests.joinAll()
                host.work.drain()
                assertEquals("late", deferred.result())
                assertEquals(PARALLELISM, hostPermits.availablePermits)
            }
        }
    }

    @Test
    fun heartbeatCannotExtendPastAttemptDeadlineOrReviveExpiredWork() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val pulse = host.graph.Node { Pulses(it) }
                val start = storage.clock.millis
                val run = host.work.start(pulse, Unit, "lease")
                val drain = launch { host.work.drain() }
                runCurrent()
                val claimed = checkNotNull(run.record()).step("write")
                assertEquals(start + 60_000, claimed.leaseUntilMillis)
                assertEquals(start + 150_000, claimed.leaseDeadlineMillis)
                repeat(2) {
                    storage.clock.advance(50.seconds)
                    pulse.beats.send(Unit)
                    runCurrent()
                }
                val reopened = ObjectWorkStore(storage.database, clock = storage.clock)
                assertEquals(start + 150_000, reopened.nextWake(host.work.scope))
                assertTrue(reopened.due(host.work.scope, start + 149_999, 1).isEmpty())
                storage.clock.advance(50.seconds)
                pulse.beats.send(Unit)
                drain.join()
                val expired = checkNotNull(run.record())
                assertEquals(RunState.Blocked, expired.state)
                assertEquals(StepState.Unknown, expired.step("write").state)
                assertNull(expired.step("write").leaseUntilMillis)
                assertEquals(2, pulse.renewals)
                assertNull(reopened.nextWake(host.work.scope))
            }
        }
    }

    @Test
    fun fanOutResultsLargerThanOnePayloadSurviveReopeningWithoutCopyingIntoTheParent() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val child = host.graph.Node { TextChild(it) }
                val parent = host.graph.Node { TextBatch(it, child) }
                val run = host.work.start(parent, listOf("a", "b"), "batch")
                host.work.drain()
                val output = checkNotNull(run.record()).step("items")
                assertNull(output.result)
                assertTrue(output.children.all { it.result == null && it.outputPath == "expand" })
                assertTrue(checkNotNull(output.childResults).aggregate)
            }
            EvolutionHost(storage).use { host ->
                val child = host.graph.Node { TextChild(it) }
                val parent = host.graph.Node { TextBatch(it, child) }
                assertEquals(listOf("a".repeat(40_000), "b".repeat(40_000)), host.work.run(parent, "batch").result())
            }
        }
    }

    @Test
    fun cancellationAfterChildInsertBeforeAdmissionReceiptFindsTheExistingChild() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val child = host.graph.Node { TextChild(it) }
                val parent = host.graph.Node { TextParent(it, child) }
                val run = host.work.start(parent, "x", "admission")
                val initial = checkNotNull(run.record())
                val at = storage.clock.millis
                val scheduled = WorkflowPlan(parent).advance(initial, at, "interrupted", PARALLELISM)
                assertTrue(storage.store.replace(initial, scheduled.record.after(initial, at)))
                val request = scheduled.spawn.single().second
                val target = WorkflowPlan(child)
                storage.store.admit(
                    RunRecord(
                        initial.scope, request.id, target.id, target.digest, request.input, at,
                        parent = run.id, policyDigest = target.descriptor.policyDigest,
                    ),
                )
                assertTrue(run.cancel())
            }
            EvolutionHost(storage).use { host ->
                val child = host.graph.Node { TextChild(it) }
                val parent = host.graph.Node { TextParent(it, child) }
                val run = host.work.execute(parent, "x", "admission")
                host.work.drain()
                assertEquals(RunState.Cancelled, run.record()?.state)
                assertEquals(RunState.Cancelled, storage.store.get(host.work.scope, "admission/item")?.state)
                assertTrue(child.writes.isEmpty())
                assertNull(storage.store.nextWake(host.work.scope))
            }
        }
    }

    @Test
    fun restartBetweenParentCompensationAndChildDispatchUndoesExactlyOnce() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val child = host.graph.Node { TextChild(it) }
                val parent = host.graph.Node { TextParent(it, child) }
                val run = host.work.start(parent, "x", "saga")
                host.work.drain()
                assertTrue(run.cancel())
                val before = checkNotNull(run.record())
                val at = storage.clock.millis
                val next = WorkflowPlan(parent).advance(before, at, "interrupted", PARALLELISM)
                assertEquals(listOf("saga/item"), next.cancel)
                assertTrue(storage.store.replace(before, next.record.after(before, at)))
                assertEquals(at, storage.store.nextWake(host.work.scope))
            }
            EvolutionHost(storage).use { host ->
                val child = host.graph.Node { TextChild(it) }
                val parent = host.graph.Node { TextParent(it, child) }
                host.work.drain()
                host.work.drain()
                val run = checkNotNull(host.work.run(parent, "saga").record())
                assertEquals(RunState.Cancelled, run.state)
                assertEquals(StepState.Undone, run.step("item").state)
                assertEquals(1, child.undos.size)
                assertNull(storage.store.nextWake(host.work.scope))
            }
        }
    }

    @Test
    fun retryAfterChildCompensationUsesANewChildAndEffectIdentity() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val child = host.graph.Node { TextChild(it) }
                val parent = host.graph.Node { TextParent(it, child) }
                val run = host.work.start(parent, "x", "retry")
                assertTrue(run.signal(parent.confirm, true))
                host.work.drain()
                val failed = checkNotNull(run.record())
                assertEquals(RunState.Failed, failed.state)
                assertNotEquals(child.writes.single(), child.undos.single())
                parent.reject = false
                assertNull(host.work.retry(run.id, failed.revision - 1, null))
                checkNotNull(host.work.retry(run.id, failed.revision, null))
                host.work.drain()
                assertEquals(40_000, run.result())
                assertEquals(2, child.writes.distinct().size)
                assertEquals(1, child.undos.size)
                val item = checkNotNull(run.record()).step("item")
                assertEquals(1L, item.effectEpoch)
                assertNotEquals(failed.step("item").children.single().id, item.children.single().id)
            }
        }
    }

    @Test
    fun signalsRejectAnonymousForeignAndExpiredSendersBeforePersisting() = runTest {
        EvolutionStorage().use { storage ->
            EvolutionHost(storage).use { host ->
                val approval = host.graph.Node { Approval(it) }
                val run = host.work.start(approval, "request", "gate")
                val sender = AuthContext(
                    PrincipalRef("approver", PrincipalKind.USER), appId = "app", tenantId = "tenant",
                    audience = "app", method = AuthMethod.ACCESS_TOKEN,
                    permissions = setOf(PermissionRef(name = "deploy.approve")),
                )
                val rejected = listOf(
                    sender.copy(method = AuthMethod.ANONYMOUS),
                    sender.copy(tenantId = "other"),
                    sender.copy(appId = "other"),
                    sender.copy(permissions = emptySet()),
                )
                for (caller in rejected) {
                    assertFailsWith<IllegalArgumentException> { run.signal(approval.decision, true, caller) }
                }
                host.work.drain()
                storage.clock.advance(1.hours)
                assertFalse(run.signal(approval.decision, true, sender))
                assertTrue(checkNotNull(run.record()).signals.isEmpty())
                host.work.drain()
                assertEquals("held request", run.result())
            }
        }
    }
}

private class Pulses(graph: Graph) : Workflow(graph, "test.pulses", "Pulses"), Durable<Unit, Int> {
    override val input by input<Unit>()
    val beats = Channel<Unit>(Channel.RENDEZVOUS)
    var renewals = 0
    val write by step(input, effect = Effect.SourceWrite) {
        repeat(3) {
            beats.receive()
            heartbeat()
            renewals++
        }
        renewals
    }
    override val output = write
}

private class TextChild(graph: Graph) : Workflow(graph, "test.text", "Text"), Durable<String, String> {
    override val input by input<String>()
    override val operatorRetry = AuthRequirement()
    val writes = mutableListOf<String>()
    val undos = mutableListOf<String>()
    val expand by step(input, effect = Effect.ProductionReversibleWrite, undo = { undos += effectKey }) {
        writes += effectKey
        it.repeat(40_000)
    }
    override val output = expand
}

private class TextBatch(graph: Graph, child: TextChild) :
    Workflow(graph, "test.batch", "Batch"), Durable<List<String>, List<String>> {
    override val input by input<List<String>>()
    val items by each(child, input)
    override val output = items
}

private class TextParent(graph: Graph, child: TextChild) :
    Workflow(graph, "test.parent", "Parent"), Durable<String, Int> {
    override val input by input<String>()
    override val operatorRetry = AuthRequirement()
    var reject = true
    val item by call(child, input)
    val confirm by signal<Boolean>()
    override val output by step(item, confirm, effect = Effect.ReadOnly) { value, approved ->
        if (reject || !approved) fail("rejected")
        value.length
    }
}
