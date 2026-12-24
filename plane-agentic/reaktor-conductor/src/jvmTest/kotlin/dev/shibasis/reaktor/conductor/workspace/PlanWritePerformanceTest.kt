package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlans
import dev.shibasis.reaktor.conductor.workspace.store.AgentProfileStore
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.measureTime

class PlanWritePerformanceTest {
    @Test fun writesWithWorkspaceSizedPreemption() {
        val root = Files.createTempDirectory("plan-write-performance")
        try {
            val owner = BoardActor(BoardActorKind.Person, "Synthetic owner")
            val actors = List(144) { BoardActor(BoardActorKind.Agent, "Synthetic agent", "codex:synthetic-$it") }
            val profiles = AgentProfileStore(root.resolve("profiles"))
            actors.forEach { profiles.identity(it) }
            val directory = Files.createDirectory(root.resolve("plans"))
            val now = 1_000_000L
            repeat(105) { index ->
                val items = List(55 + if (index < 11) 1 else 0) { item ->
                    val doing = index < 88 && item == 0
                    PlanItem("item-$item", "Synthetic task $item", detail = "Synthetic detail ".repeat(34),
                        by = actors[(index * 11 + item) % actors.size].takeUnless { doing } ?: actors[index % 17],
                        status = when {
                            doing -> PlanStatus.Doing
                            item < 12 -> PlanStatus.Todo
                            item < 49 -> PlanStatus.Done
                            else -> PlanStatus.Dropped
                        },
                        refs = List(if (item < 50) 2 else 1) { ref -> "file:synthetic/$index/$item/$ref.kt" },
                    )
                }
                val plan = WorkPlan("hangar:synthetic-$index", "Synthetic plan $index", items = items,
                    createdBy = owner, createdAt = now, updatedAt = now, revision = 1,
                    changes = List(35) { change ->
                        PlanChange(change.toLong(), now, actors[(index + change) % actors.size], listOf("Synthetic change"))
                    })
                Files.writeString(directory.resolve("hangar-synthetic-$index.json"), ConductorJson.encodeToString(WorkPlan.serializer(), plan))
            }
            var lookups = 0
            lateinit var store: WorkspacePlans
            store = WorkspacePlans(directory, clock = { now }, identity = { actor ->
                if (actor.kind == BoardActorKind.Agent) {
                    lookups++
                    profiles.identity(actor).actor
                } else actor
            }, messages = { _, _, _ ->
                store.preemptPlans({ actor ->
                    lookups++
                    val configured = profiles.identity(actor).profile
                    store.next(null, actor) { id -> configured.takeIf { it.id == id } ?: profiles.read(id) }
                }) { _, _ -> }
            })
            store.use {
                assertEquals(105, store.list().size)
                val elapsed = measureTime {
                    store.write("hangar:synthetic-0", PlanPatch(message = "Synthetic status note"), owner)
                }
                println("plan-write-performance lookups=$lookups elapsedMs=${elapsed.inWholeMilliseconds}")
                assertTrue(lookups < 600, "Too many identity lookups for one workspace write: $lookups")
                assertEquals(2, store.plan("hangar:synthetic-0")?.revision)
            }
        } finally {
            root.toFile().deleteTreeSafely(within = root.parent.toFile())
        }
    }
}
