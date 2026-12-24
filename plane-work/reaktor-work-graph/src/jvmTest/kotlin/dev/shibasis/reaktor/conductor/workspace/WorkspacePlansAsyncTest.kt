package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlans
import dev.shibasis.reaktor.conductor.workspace.taskgraph.PlanProfile
import dev.shibasis.reaktor.core.digest.Sha256
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WorkspacePlansAsyncTest {
    private val person = BoardActor(BoardActorKind.Person, "Owner")
    private val agent = BoardActor(BoardActorKind.Agent, "codex", session = "codex:c1", agent = "agent:codex:c1")

    @Test
    fun writeAsyncAndNextAsyncAvoidRunBlockingAndDeliverNotifications() = runBlocking {
        val dir = Files.createTempDirectory("plans-async-test")
        val delivered = mutableListOf<Long>()
        try {
            WorkspacePlans(
                dir.resolve("plans"),
                resolveRefs = { refs, _ ->
                    delay(5)
                    refs.associateWith { listOf(it) }
                },
                messages = { plan, _, _ -> delivered += plan.revision },
            ).use { plans ->
                val created = plans.writeAsync(
                    "hangar:async-1",
                    PlanPatch(
                        title = "Async Plan",
                        ops = listOf(
                            PlanOp.Add("Step A", key = "a", refs = listOf("file:foo.kt")),
                            PlanOp.Add("Step B", key = "b", after = listOf("a")),
                        ),
                    ),
                    person,
                )
                assertTrue(created.refused.isEmpty())
                assertEquals(1L, created.plan.revision)
                assertEquals(listOf(1L), delivered)

                val picked = plans.nextAsync(
                    thread = "hangar:async-1",
                    by = agent,
                    take = true,
                    profile = {
                        object : PlanProfile {
                            override val planKinds: Set<PlanKind> = emptySet()
                            override val planRefs: List<String> = emptyList()
                        }
                    },
                )
                val selected = assertNotNull(picked.candidate)
                assertEquals("a", selected.item.id)
                assertEquals(PlanStatus.Doing, selected.item.status)

                val digest = Sha256.hex("decl-v1".encodeToByteArray())
                val imported = plans.importDeclarationAsync(
                    "hangar:async-2",
                    PlanPatch(
                        base = 0L,
                        requestId = digest,
                        title = "Declared Async",
                        ops = listOf(PlanOp.Add("Item X", key = "x")),
                    ),
                    person,
                )
                assertTrue(imported.refused.isEmpty())
                assertEquals(1L, imported.plan.revision)

                val concurrent = (1..4).map { i ->
                    async {
                        plans.writeAsync(
                            "hangar:async-2",
                            PlanPatch(ops = listOf(PlanOp.Add("Concurrent $i", key = "c$i"))),
                            person,
                        )
                    }
                }.awaitAll()
                assertTrue(concurrent.all { it.refused.isEmpty() })
                assertEquals(5, plans.read("hangar:async-2").plan.items.size)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
