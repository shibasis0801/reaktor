@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.layout.incremental

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import dev.shibasis.reaktor.blueprint.BlueprintAuthority
import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.BlueprintGroup
import dev.shibasis.reaktor.blueprint.BlueprintNode
import dev.shibasis.reaktor.blueprint.BlueprintSceneHost
import dev.shibasis.reaktor.blueprint.BlueprintSceneScope
import dev.shibasis.reaktor.blueprint.graph.Detail
import dev.shibasis.reaktor.blueprint.graph.LayoutRequest
import dev.shibasis.reaktor.blueprint.layout.ElkWorkers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LatestLayoutTest {
    @Test
    fun rapidMutationsOnlyCommitTheLatestNestedLayout() = runBlocking(Dispatchers.Swing) {
        val scope = BlueprintSceneScope("workspace", BlueprintAuthority(), "plan")
        val revision = mutableStateOf(1)
        val started = AtomicInteger()
        val cancelled = AtomicInteger()
        val workers = ConcurrentHashMap.newKeySet<String>()
        val active = AtomicInteger()
        val peakActive = AtomicInteger()
        val committed = mutableSetOf<Int>()
        val scene = ImageComposeScene(200, 120, coroutineContext = Dispatchers.Swing) {
            val current = BlueprintSceneHost(scope, revision.value, revision.value) { key ->
                workers.add(Thread.currentThread().name)
                val nowActive = active.incrementAndGet()
                peakActive.accumulateAndGet(nowActive, ::maxOf)
                val candidate = try {
                    val child = BlueprintGroup("steps", "Steps", (1..key).map { BlueprintNode("step-$it", 0) })
                    val parent = BlueprintNode(child.key, 0, group = child)
                    BlueprintEngine.layout(
                        LayoutRequest(Detail.Ports, nested = true),
                        listOf(BlueprintGroup("plan", "Plan", listOf(parent))), emptyList(), 1.5,
                    )
                } finally {
                    active.decrementAndGet()
                }
                started.set(key)
                if (key < 10) {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.incrementAndGet()
                    }
                }
                candidate
            }
            SideEffect {
                current.failure?.let { throw it }
                current.scene?.let {
                    assertTrue(it.value.layoutFailures.isEmpty())
                    assertEquals(it.key, it.source)
                    committed.add(it.key)
                }
            }
        }
        var time = 0L
        suspend fun until(done: () -> Boolean) = withTimeout(15_000) {
            do {
                Snapshot.sendApplyNotifications()
                time += 16_666_667
                scene.render(time).close()
                delay(2)
            } while (!done())
        }
        try {
            for (index in 1..10) {
                revision.value = index
                until { started.get() == index }
            }
            until { committed.isNotEmpty() && cancelled.get() == 9 }
            assertEquals(setOf(10), committed)
            assertTrue(peakActive.get() <= ElkWorkers.Parallelism, "peakActive=${peakActive.get()} workers=$workers")
            assertTrue(workers.all { it.startsWith("Reaktor-ELK-") }, "workers=$workers")
        } finally {
            scene.close()
        }
    }
}
