package dev.shibasis.reaktor.graph.composition

import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.state.tla
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FiberCompositionTest {

    @Test
    fun fiberLifecycleMachineIsValidAndExportable() {
        val exploration = FiberLifecycle.assertValid()
        assertEquals(
            listOf(FiberLifecycle.begin, FiberLifecycle.finish),
            exploration.shortestPath(FiberPhase.Active)?.map { it.move },
        )
        assertTrue(FiberLifecycle.tla("FiberLifecycle").contains("MODULE FiberLifecycle"))
    }

    @Test
    fun effectAccumulatorRevertsInLifoOrderAndVerseTransactRollsBackLocally() = runTest {
        val log = mutableListOf<String>()
        val root = EffectAccumulator()
        val scope = EffectScope(root) { true }

        scope.acquire {
            log += "acquire-1"
            EffectInverse { log += "revert-1" }
        }
        val chosen = scope.orElse(
            primary = {
                acquire {
                    log += "speculative-a"
                    EffectInverse { log += "revert-spec-a" }
                }
                decide(false) { "guard rejected" }
                "primary"
            },
            fallback = {
                acquire {
                    log += "fallback-b"
                    EffectInverse { log += "revert-fallback-b" }
                }
                "fallback"
            },
        )
        assertEquals("fallback", chosen)
        assertEquals(listOf("acquire-1", "speculative-a", "revert-spec-a", "fallback-b"), log)

        root.revertAll()
        assertEquals(
            listOf("acquire-1", "speculative-a", "revert-spec-a", "fallback-b", "revert-fallback-b", "revert-1"),
            log,
        )
    }

    @Test
    fun raceFirstRevertsLosingBranchAcquisitions() = runTest {
        val log = mutableListOf<String>()
        val root = EffectAccumulator()
        val scope = EffectScope(root) { true }
        val slowGate = CompletableDeferred<Unit>()

        val winner = scope.raceFirst(
            listOf(
                {
                    acquire {
                        log += "slow-open"
                        EffectInverse { log += "slow-close" }
                    }
                    slowGate.await()
                    "slow"
                },
                {
                    acquire {
                        log += "fast-open"
                        EffectInverse { log += "fast-close" }
                    }
                    "fast"
                },
            ),
        )

        assertEquals("fast", winner)
        assertFalse("fast-close" in log)
        if ("slow-open" in log) {
            assertTrue("slow-close" in log)
        }
        root.revertAll()
        assertTrue("fast-close" in log)
    }

    @Test
    fun consumerFinishesTeardownUsingFrozenCommittedViewBeforeProviderUnloads() = runTest {
        val dbKey = CoeffectKey.simple<MutableList<String>>("db", "db.v1")
        val events = mutableListOf<String>()
        val consumerTeardownGate = CompletableDeferred<Unit>()
        val consumerEnteredTeardown = CompletableDeferred<Unit>()
        val runtime = FiberRuntime(this)

        val provider = runtime.insert(
            FiberComponent(
                name = "db-provider",
                provide = setOf(dbKey),
            ) {
                val pool = mutableListOf("open")
                provide(dbKey, pool)
                effects.acquire {
                    events += "provider-up"
                    EffectInverse {
                        pool += "closed"
                        events += "provider-down"
                    }
                }
            },
        )
        runtime.insert(
            FiberComponent(
                name = "db-consumer",
                inject = setOf(dbKey),
            ) {
                val pool = get(dbKey)
                effects.acquire {
                    events += "consumer-up"
                    EffectInverse {
                        consumerEnteredTeardown.complete(Unit)
                        consumerTeardownGate.await()
                        val stillOpen = "closed" !in pool
                        events += if (stillOpen) "consumer-down-clean" else "consumer-saw-closed-provider"
                    }
                }
            },
        )
        runtime.quiesce()
        assertEquals(listOf("provider-up", "consumer-up"), events)

        runtime.retire(provider.id)
        consumerEnteredTeardown.await()
        assertFalse("provider-down" in events)
        consumerTeardownGate.complete(Unit)
        runtime.quiesce()

        assertEquals(
            listOf("provider-up", "consumer-up", "consumer-down-clean", "provider-down"),
            events,
        )
    }

    @Test
    fun midActivationTargetChangeDivertsAndRevertsPartialAcquisitions() = runTest {
        val key = CoeffectKey.simple<String>("svc", "svc.v1")
        val stepGate = CompletableDeferred<Unit>()
        val enteredFirstStep = CompletableDeferred<Unit>()
        val log = mutableListOf<String>()
        val runtime = FiberRuntime(this)

        val provider = runtime.insert(
            FiberComponent(name = "svc-provider", provide = setOf(key)) {
                provide(key, "ok")
            },
        )
        runtime.quiesce()

        val consumer = runtime.insert(
            FiberComponent(name = "slow-consumer", inject = setOf(key)) {
                effects.acquire {
                    log += "step-1"
                    EffectInverse { log += "undo-1" }
                }
                enteredFirstStep.complete(Unit)
                stepGate.await()
                effects.step {
                    acquire {
                        log += "step-2"
                        EffectInverse { log += "undo-2" }
                    }
                }
            },
        )
        enteredFirstStep.await()
        runtime.retire(provider.id)
        stepGate.complete(Unit)
        runtime.quiesce()

        assertEquals(FiberPhase.Inactive, consumer.phase)
        assertEquals(listOf("step-1", "undo-1"), log)
    }

    @Test
    fun quiescentConfluenceMatchesCleanStaticBoot() = runTest {
        val keyA = CoeffectKey.simple<String>("a", "a.v1")
        val keyB = CoeffectKey.simple<String>("b", "b.v1")
        val dynamicState = linkedSetOf<String>()
        val staticState = linkedSetOf<String>()

        fun buildComponents(bag: MutableSet<String>): Triple<FiberComponent, FiberComponent, FiberComponent> {
            val compA = FiberComponent(name = "compA", provide = setOf(keyA)) {
                provide(keyA, "A")
                effects.acquire {
                    bag += "A"
                    EffectInverse { bag -= "A" }
                }
            }
            val compB = FiberComponent(name = "compB", inject = setOf(keyA), provide = setOf(keyB)) {
                provide(keyB, "${get(keyA)}->B")
                effects.acquire {
                    bag += "B"
                    EffectInverse { bag -= "B" }
                }
            }
            val compC = FiberComponent(name = "compC", inject = setOf(keyB)) {
                val label = get(keyB)
                effects.acquire {
                    bag += "C:$label"
                    EffectInverse { bag -= "C:$label" }
                }
            }
            return Triple(compA, compB, compC)
        }

        val dynamicRuntime = FiberRuntime(this)
        val (dA, dB, dC) = buildComponents(dynamicState)
        val hC = dynamicRuntime.insert(dC)
        val hA1 = dynamicRuntime.insert(dA)
        val hB = dynamicRuntime.insert(dB)
        dynamicRuntime.quiesce()
        dynamicRuntime.retire(hA1.id)
        dynamicRuntime.quiesce()
        dynamicRuntime.remove(hA1.id)
        dynamicRuntime.insert(dA)
        dynamicRuntime.quiesce()
        assertEquals(FiberPhase.Active, hC.phase)
        assertEquals(FiberPhase.Active, hB.phase)

        val staticRuntime = FiberRuntime(this)
        val (sA, sB, sC) = buildComponents(staticState)
        staticRuntime.insert(sA)
        staticRuntime.insert(sB)
        staticRuntime.insert(sC)
        staticRuntime.quiesce()

        assertEquals(staticState, dynamicState)
    }

    @Test
    fun monoidInterceptionAttenuatesLiveWithoutReloadAndDelimiterReassignsRealmMinimally() = runTest {
        val fsKey = CoeffectKey<String, Set<String>>(
            name = "fs",
            fingerprint = "fs.v1",
            emptyMeta = emptySet(),
            mergeMeta = { componentAllowed, contextAllowed ->
                when {
                    componentAllowed.isEmpty() -> contextAllowed
                    contextAllowed.isEmpty() -> componentAllowed
                    else -> componentAllowed intersect contextAllowed
                }
            },
        )
        var consumerActivations = 0
        lateinit var readEffective: () -> String
        val runtime = FiberRuntime(this)

        runtime.insert(
            FiberComponent(name = "fs-provider", provide = setOf(fsKey)) {
                provideWithMeta(fsKey) { allowed -> allowed.sorted().joinToString(",") }
            },
        )
        val consumer = runtime.insert(
            FiberComponent(name = "fs-consumer", inject = setOf(fsKey)) {
                consumerActivations++
                readEffective = { get(fsKey, setOf("/tmp", "/etc")) }
            },
        )
        runtime.quiesce()
        assertEquals("/etc,/tmp", readEffective())
        assertEquals(1, consumerActivations)

        runtime.intercept(consumer.id, fsKey, setOf("/tmp"))
        assertEquals("/tmp", readEffective())
        assertEquals(1, consumerActivations)

        runtime.reassignRealm(consumer.id, fsKey, RealmId("sandbox"))
        runtime.quiesce()
        assertEquals(FiberPhase.Inactive, consumer.phase)
    }

    @Test
    fun serviceBrokerSwapsProvidersWithoutReloadingConsumerAndHotSwapRollsBackOnFailure() = runTest {
        val brokerKey = CoeffectKey.simple<ServiceBroker<String>>("rpc-broker", "rpc.v1")
        val broker = ServiceBroker<String>()
        var consumerActivations = 0
        val runtime = FiberRuntime(this)

        runtime.insert(
            FiberComponent(name = "broker", provide = setOf(brokerKey)) {
                provide(brokerKey, broker)
            },
        )
        runtime.insert(
            FiberComponent(name = "consumer", inject = setOf(brokerKey)) {
                consumerActivations++
            },
        )
        val v1 = runtime.insert(
            FiberComponent(name = "backend-v1", inject = setOf(brokerKey)) {
                get(brokerKey).register(effects, "v1", "impl-v1", weight = 1)
            },
        )
        runtime.quiesce()
        assertEquals("impl-v1", broker.invoke { it })
        assertEquals(1, consumerActivations)

        runtime.insert(
            FiberComponent(name = "backend-v2", inject = setOf(brokerKey)) {
                get(brokerKey).register(effects, "v2", "impl-v2", weight = 1)
            },
        )
        runtime.quiesce()
        broker.setWeight("v1", 0)
        assertEquals("impl-v2", broker.invoke { it })
        runtime.retire(v1.id)
        runtime.quiesce()
        assertEquals(listOf("v2"), broker.activeProviderIds)
        assertEquals(1, consumerActivations)

        val broken = FiberComponent(name = "broken-backend", inject = setOf(brokerKey)) {
            error("boom during init")
        }
        val activeV2 = runtime.allFibers.first { it.component.name == "backend-v2" }
        assertFailsWith<IllegalStateException> {
            runtime.hotSwap(activeV2.id, broken)
        }
        assertEquals(listOf("v2"), broker.activeProviderIds)
    }

    @Test
    fun rejectsCyclesAndIsolatesMismatchedStructuralFingerprints() = runTest {
        val keyA = CoeffectKey.simple<String>("svcA", "svcA.v1")
        val keyB = CoeffectKey.simple<String>("svcB", "svcB.v1")
        val keyAv2 = CoeffectKey.simple<String>("svcA", "svcA.v2")
        val runtime = FiberRuntime(this)

        runtime.insert(FiberComponent(name = "nodeA", inject = setOf(keyB), provide = setOf(keyA)) {
            provide(keyA, "a")
        })
        assertFailsWith<IllegalArgumentException> {
            runtime.insert(FiberComponent(name = "nodeB", inject = setOf(keyA), provide = setOf(keyB)) {
                provide(keyB, "b")
            })
        }

        val v1Provider = FiberComponent(name = "p1", provide = setOf(keyA)) { provide(keyA, "v1") }
        val v2Consumer = FiberComponent(name = "c2", inject = setOf(keyAv2)) {}
        val freshRuntime = FiberRuntime(this)
        freshRuntime.insert(v1Provider)
        val c2 = freshRuntime.insert(v2Consumer)
        freshRuntime.quiesce()
        assertEquals(FiberPhase.Inactive, c2.phase)
    }
}
