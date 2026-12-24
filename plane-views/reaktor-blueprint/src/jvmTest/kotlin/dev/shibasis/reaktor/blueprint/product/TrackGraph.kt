package dev.shibasis.reaktor.blueprint.product

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame

/** Tracks of work below one another, on a map that folds its cards as it gets smaller. Their owners have no cards. */
internal class TrackGraph(
    private val cards: Int = 6,
    private val tracks: List<String> = listOf("Write the report", "Prepare the talk"),
    progress: Float? = .5f,
    override val reading: SurfaceGraphReading = SurfaceGraphReading(dockBelow = Dp.Infinity),
) : RigGraph {
    override val sizeOnly get() = false
    override val links = emptyList<SurfaceGraphLink>()
    override val nodes = tracks.flatMap { track ->
        List(cards) { SurfaceGraphNode("$track-$it", "Task ${it + 1}", "Nobody yet", track, Color.Green) }
    }
    override val groups = tracks.map {
        SurfaceGraphGroup(it, it, "3 of 6 done", Color.Green, owner = "$it-plan", progress = progress)
    }
    override val layout: BlueprintLayout<String> = place()

    private fun place(): BlueprintLayout<String> {
        val width = Margin * 2 + cards * Width + (cards - 1) * Gap
        val placed = tracks.flatMapIndexed { row, track ->
            List(cards) {
                Card("$track-$it", Margin + it * (Width + Gap), row * Pitch + Header, Width, Height, emptyList(), 0)
            }
        }
        val frames = tracks.mapIndexed { row, track ->
            val held = List(cards) { "$track-$it" }.toSet()
            Frame(track, track, 0.0, row * Pitch, width, FrameHeight, held, emptyList(), false)
        }
        return BlueprintLayout("tracks", placed.associateBy { it.id }, frames, emptyList(), width, tracks.size * Pitch)
    }

    private companion object {
        const val Width = 272.0
        const val Height = 124.0
        const val Gap = 28.0
        const val Margin = 32.0
        const val Header = 88.0
        const val FrameHeight = 244.0
        const val Pitch = 308.0
    }
}
