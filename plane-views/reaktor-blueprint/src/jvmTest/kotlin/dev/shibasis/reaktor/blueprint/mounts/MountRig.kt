@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.mounts

import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import dev.shibasis.reaktor.blueprint.MetalTarget
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphAppearance
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphLink
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlin.test.assertTrue

internal class MountRig(
    width: Int,
    height: Int,
    density: Float = 1f,
    gpu: Boolean = false,
    content: @Composable () -> Unit,
) : AutoCloseable {
    val scene = ImageComposeScene(
        width, height, Density(density), coroutineContext = Dispatchers.Unconfined, content = content,
    )
    private val target = if (gpu) MetalTarget(width, height).also { it.attach(scene) } else null
    private var time = 0L
    private var last = IntArray(0)

    fun frame(): Double {
        val started = System.nanoTime()
        Snapshot.sendApplyNotifications()
        time += 16_666_667L
        scene.render(time).use { image ->
            target?.finish()
            if (target == null) {
                last = IntArray(image.width * image.height).also { image.toComposeImageBitmap().readPixels(it) }
            }
        }
        return (System.nanoTime() - started) / 1e6
    }

    fun distinctColours(): Int = last.toSet().size

    suspend fun until(message: String, limit: Int = 300, condition: () -> Boolean) {
        repeat(limit) {
            if (condition()) return
            frame()
            delay(1)
        }
        assertTrue(condition(), message)
    }

    suspend fun frames(count: Int) = repeat(count) {
        frame()
        delay(1)
    }

    fun key(key: Key, shift: Boolean = false): Boolean {
        val handled = scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isShiftPressed = shift))
        scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, isShiftPressed = shift))
        return handled
    }

    fun nodes(): List<SemanticsNode> = scene.semanticsOwners.flatMap { walk(it.unmergedRootSemanticsNode) }

    fun actions(): Set<String> =
        nodes().flatMap { it.config.getOrNull(SemanticsActions.CustomActions).orEmpty() }.mapTo(HashSet()) { it.label }

    private fun walk(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::walk)

    override fun close() {
        scene.close()
        target?.close()
    }

    companion object {
        val metal: Boolean = System.getProperty("os.name").orEmpty().startsWith("Mac")
    }
}

internal object GraphFixtures {
    fun fifty(): BlueprintLayout<String> {
        val cards = (0 until 50).map { i ->
            Card("n$i", 60.0 + i % 8 * 300.0, 80.0 + i / 8 * 200.0, 240.0, 96.0, emptyList(), 0)
        }
        val byId = cards.associateBy { it.id }
        fun wire(from: String, to: String, reversed: Boolean = false): Link {
            val a = byId.getValue(from)
            val b = byId.getValue(to)
            val points = listOf(a.x + a.width to a.y + a.height / 2, b.x to b.y + b.height / 2)
            val id = "$from>$to"
            return Link(id, from, to, null, null, LinkKind.Wire, listOf(id), points, reversed = reversed)
        }
        val links = buildList {
            for (chain in 0 until 5) {
                for (step in 0 until 7) add(wire("n${chain * 8 + step}", "n${chain * 8 + step + 1}"))
            }
            add(wire("n0", "n9"))
            add(wire("n9", "n18"))
            add(wire("n17", "n2"))
            add(wire("n30", "n25"))
            add(wire("n33", "n41", reversed = true))
        }
        val frames = (0 until 5).map { chain ->
            val members = (0 until 8).mapTo(LinkedHashSet()) { "n${chain * 8 + it}" }
            val top = 40.0 + chain * 200.0
            Frame("chain-$chain", "Chain $chain", 40.0, top, 2_400.0, 160.0, members, emptyList(), false)
        }
        return BlueprintLayout("fifty", cards.associateBy { it.id }, frames, links, 2_500.0, 1_500.0)
    }

    val appearance = SurfaceGraphAppearance(
        canvas = Color.White,
        card = Color.LightGray,
        text = Color.Black,
        muted = Color.Gray,
        line = Color.DarkGray,
        selected = Color.Blue,
    )

    fun nodes(layout: BlueprintLayout<String>): List<SurfaceGraphNode> = layout.cards.keys.map { id ->
        SurfaceGraphNode(id, "Card $id", "Fixture", layout.frames.firstOrNull { id in it.nodes }?.key ?: "loose")
    }

    fun links(layout: BlueprintLayout<String>): List<SurfaceGraphLink> = layout.links.map { link ->
        val source = if (link.reversed) link.to else link.from
        SurfaceGraphLink(link.id, source, if (link.reversed) link.from else link.to)
    }
}
