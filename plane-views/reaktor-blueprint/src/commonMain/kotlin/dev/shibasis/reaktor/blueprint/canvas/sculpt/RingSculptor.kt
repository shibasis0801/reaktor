package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.graphics.toArgb
import dev.shibasis.reaktor.blueprint.BlueprintRing
import dev.shibasis.reaktor.blueprint.BlueprintRingArc
import dev.shibasis.reaktor.blueprint.BlueprintRingMark
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphMesh
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphStroker
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** Draws a card's ring. Arcs start at the top and run clockwise, and each mark has a texture of its own. */
internal class RingSculptor(private val pen: SurfaceGraphStroker, private val palette: SculptPalette) {
    private var x = 0f
    private var y = 0f
    private var radius = 0f
    private var unit = 1f
    private var pixel = 1f
    private var strength = 1f

    fun draw(mesh: SurfaceGraphMesh, ring: BlueprintRing, box: SculptBox, centered: Boolean = false) {
        unit = box.zoom
        pixel = box.pixel
        strength = box.strength
        x = box.left + box.length(SculptSpec.RingX)
        y = if (centered) box.top + box.height / 2f else box.top + box.length(SculptSpec.RingY)
        radius = box.length(SculptSpec.RingSize / 2 - Band / 2, pixel * 1.5f)
        val track = if (ring.arcs.isEmpty()) 0.6f else 0.3f
        sweep(mesh, 0f, FullTurn, radius, 1f, palette.line.toArgb(), track)
        var from = 0f
        for (arc in ring.arcs) {
            val turn = (arc.share.coerceIn(0f, 1f) * FullTurn).coerceIn(ShortestArc, FullTurn)
            arc(mesh, arc, from, turn)
            from += turn
        }
    }

    private fun arc(mesh: SurfaceGraphMesh, arc: BlueprintRingArc, from: Float, turn: Float) {
        val color = arc.color.toArgb()
        val plain = radius < PatternRadius * pixel
        when {
            arc.mark == BlueprintRingMark.Diamond -> diamond(mesh, from + turn / 2, color)
            arc.mark == BlueprintRingMark.Solid || plain -> sweep(mesh, from, turn, radius, Band, color, 1f)
            arc.mark == BlueprintRingMark.Hollow -> rails(mesh, from, turn, color, spread = 0.95f, width = 0.9f)
            arc.mark == BlueprintRingMark.Double -> rails(mesh, from, turn, color, spread = 1.7f, width = 1.5f)
            else -> dashes(mesh, arc.mark, from, turn, color)
        }
    }

    private fun rails(mesh: SurfaceGraphMesh, from: Float, turn: Float, color: Int, spread: Float, width: Float) {
        sweep(mesh, from, turn, radius + spread * unit, width, color, 1f)
        sweep(mesh, from, turn, radius - spread * unit, width, color, 1f)
    }

    private fun dashes(mesh: SurfaceGraphMesh, mark: BlueprintRingMark, from: Float, turn: Float, color: Int) {
        val (on, off) = when (mark) {
            BlueprintRingMark.Hatched -> 0.13f to 0.2f
            BlueprintRingMark.Dotted -> 0.26f to 0.34f
            else -> 0.62f to 0.3f
        }
        if (mark == BlueprintRingMark.Hatched) sweep(mesh, from, turn, radius, Band, color, 0.35f)
        var at = 0f
        while (at < turn) {
            sweep(mesh, from + at, minOf(on, turn - at), radius, Band, color, 1f)
            at += on + off
        }
    }

    private fun diamond(mesh: SurfaceGraphMesh, angle: Float, color: Int) {
        val size = max(4f * unit, pixel * 2)
        val cx = x + radius * cos(angle - Quarter)
        val cy = y + radius * sin(angle - Quarter)
        pen.clear()
        pen.point(cx, cy - size)
        pen.point(cx + size, cy)
        pen.point(cx, cy + size)
        pen.point(cx - size, cy)
        pen.fill(mesh, pixel, color, size)
    }

    private fun sweep(
        mesh: SurfaceGraphMesh,
        from: Float,
        turn: Float,
        radius: Float,
        width: Float,
        color: Int,
        alpha: Float,
    ) {
        val steps = max(2, (abs(turn) * (6f + radius / 4f)).toInt()).coerceAtMost(48)
        pen.clear()
        for (step in 0..steps) {
            val angle = from + turn * step / steps - Quarter
            pen.point(x + radius * cos(angle), y + radius * sin(angle))
        }
        pen.stroke(mesh, max(width * unit, pixel) / 2, pixel, color, alpha * strength)
    }

    private companion object {
        const val Band = 2.6f
        const val FullTurn = (2 * PI).toFloat()
        const val Quarter = (PI / 2).toFloat()

        /** The shortest arc that can still be seen. The label carries the exact numbers. */
        const val ShortestArc = 0.32f

        /** Below this radius on screen a texture would blur, so the arc is drawn whole. */
        const val PatternRadius = 5f
    }
}
