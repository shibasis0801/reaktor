@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlueprintSceneHostTest {
    @Test
    fun overlayUpdatesKeepGeometryAndOnlyTheLatestLayoutCanCommit() = runBlocking(Dispatchers.Swing) {
        val authority = BlueprintAuthority("tenant", "reader")
        val scope = mutableStateOf(BlueprintSceneScope("workspace", authority, "source"))
        val geometry = mutableStateOf<String?>("a")
        val overlay = mutableStateOf("original")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        lateinit var shown: BlueprintPresentation<String, String, String>
        val scene = ImageComposeScene(160, 100, coroutineContext = Dispatchers.Swing) {
            val current = BlueprintSceneHost(
                scope.value, geometry.value, overlay.value, cached = { if (it == "a") "first" else null },
            ) { key ->
                assertFalse(SwingUtilities.isEventDispatchThread())
                calls.incrementAndGet()
                when (key) {
                    "slow" -> withContext(NonCancellable) {
                        started.complete(Unit)
                        release.await()
                        "obsolete"
                    }
                    "fail" -> error("Layout failed")
                    else -> "ready-$key"
                }
            }
            SideEffect { shown = current }
        }
        var time = 0L
        suspend fun render() {
            Snapshot.sendApplyNotifications()
            time += 16_666_667L
            scene.render(time).close()
            delay(2)
        }
        suspend fun until(done: () -> Boolean) {
            withTimeout(5_000) {
                do {
                    render()
                } while (!done())
            }
        }
        try {
            until { shown.scene?.value == "first" }
            repeat(8) { index ->
                overlay.value = "overlay-$index"
                until { shown.scene?.source == overlay.value }
            }
            assertEquals(0, calls.get())
            geometry.value = null
            overlay.value = "replacement"
            until { shown.pending }
            assertEquals("overlay-7", shown.scene?.source)
            geometry.value = "slow"
            until { started.isCompleted }
            assertEquals("first", shown.scene?.value)
            geometry.value = "newer"
            until { shown.scene?.value == "ready-newer" }
            assertEquals("replacement", shown.scene?.source)
            release.complete(Unit)
            repeat(6) { render() }
            assertEquals("newer", shown.scene?.key)
            geometry.value = "fail"
            until { shown.failure != null }
            assertFalse(shown.pending)
            assertEquals("newer", shown.scene?.key)
            assertEquals(3, calls.get())
            assertEquals(3L, shown.layoutStarts)
            for (incompatible in listOf(
                scope.value.copy(workspace = "another"),
                scope.value.copy(authority = authority.copy(tenant = "other")),
                scope.value.copy(authority = authority.copy(security = "restricted")),
                scope.value.copy(source = "different"),
            )) {
                geometry.value = "a"
                until { shown.scene?.key == "a" }
                scope.value = incompatible
                geometry.value = null
                until { shown.pending }
                assertNull(shown.scene)
                assertTrue(shown.layoutStarts == 0L)
            }
        } finally {
            release.complete(Unit)
            scene.close()
        }
    }
}
