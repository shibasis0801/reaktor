package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintRowLook
import dev.shibasis.reaktor.blueprint.canvas.BlueprintType
import dev.shibasis.reaktor.blueprint.canvas.contrasting
import kotlin.math.max

/**
 * Paints the rows of a page: every row of an opened card, or the first few of a closed one and a line that counts the
 * rest. A mark before each row says whether it is untouched, begun or done. A dot at an edge says it has wires.
 */
internal class PlateRows(type: BlueprintType, private val ink: SculptInk, private val shelf: TextShelf) {
    private val name = TextKind(type, 12.5f)
    private val more = TextKind(type, 12.5f, FontWeight.Medium)
    private val tick = Path()

    fun DrawScope.draw(look: BlueprintCardLook, box: SculptBox, stack: PlateStack, seen: Rect, alpha: Float) {
        val rows = shownRows(look)
        val height = stack.rowHeight
        rows.forEachIndexed { at, row ->
            val middle = box.top + stack.rowMiddle(at)
            if (middle + height > seen.top && middle - height < seen.bottom) row(row, box, stack, middle, alpha)
        }
        val rest = look.plate?.more?.takeIf { look.rows.isEmpty() } ?: return
        val words = shelf.place(rest, more, stack.zoom, box.width - stack.side * 2 - textLeft(stack)) ?: return
        val top = box.top + stack.rowMiddle(rows.size) - words.height / 2
        with(words) { draw(Offset(box.left + stack.side + textLeft(stack), top), ink.muted, alpha) }
    }

    private fun DrawScope.row(row: BlueprintRowLook, box: SculptBox, stack: PlateStack, middle: Float, alpha: Float) {
        if (row.content.selected) {
            val area = Size(box.width - stack.side, stack.rowHeight)
            val at = Offset(box.left + stack.side / 2, middle - area.height / 2)
            drawRoundRect(ink.accent.copy(alpha = SelectedFill * alpha), at, area, CornerRadius(4f * stack.zoom))
        }
        mark(row, box.left + stack.side + markRadius(stack), middle, markRadius(stack), alpha)
        row.input?.let { drawCircle(it.copy(alpha = alpha), dotRadius(stack), Offset(box.left, middle)) }
        row.output?.let { drawCircle(it.copy(alpha = alpha), dotRadius(stack), Offset(box.right, middle)) }
        val left = box.left + stack.side + textLeft(stack)
        val words = shelf.place(row.content.text, name, stack.zoom, box.right - stack.side - left) ?: return
        with(words) { draw(Offset(left, middle - words.height / 2), row.content.textColor, alpha) }
    }

    private fun DrawScope.mark(row: BlueprintRowLook, x: Float, y: Float, radius: Float, alpha: Float) {
        val at = Offset(x, y)
        val color = row.content.color.copy(alpha = alpha)
        if (row.done) {
            drawCircle(color, radius, at)
            return tick(at, radius, row.content.color.contrasting().copy(alpha = alpha))
        }
        val begun = row.content.filled
        val ring = if (begun) color else ink.muted.copy(alpha = alpha * Untouched)
        drawCircle(ring, radius - RingWidth / 2, at, style = Stroke(RingWidth))
        if (begun) drawArc(color, HalfFrom, HalfTurn, true, at - Offset(radius, radius), Size(radius * 2, radius * 2))
    }

    private fun DrawScope.tick(at: Offset, radius: Float, color: Color) {
        tick.reset()
        tick.moveTo(at.x - radius * 0.45f, at.y + radius * 0.02f)
        tick.lineTo(at.x - radius * 0.1f, at.y + radius * 0.4f)
        tick.lineTo(at.x + radius * 0.5f, at.y - radius * 0.35f)
        drawPath(tick, color, style = Stroke(max(1f, radius * 0.3f), cap = StrokeCap.Round, join = StrokeJoin.Round))
    }

    companion object {
        private const val Mark = 5f
        private const val MarkFloor = 3.5f
        private const val MarkGap = 8f
        private const val Dot = 3.5f
        private const val DotFloor = 2f
        private const val RingWidth = 1.2f
        private const val Untouched = 0.6f
        private const val SelectedFill = 0.18f
        private const val HalfFrom = 90f
        private const val HalfTurn = 180f

        /** The rows a page lists for [look]. */
        fun shownRows(look: BlueprintCardLook): List<BlueprintRowLook> =
            look.rows.ifEmpty { look.plate?.preview.orEmpty() }

        private fun markRadius(stack: PlateStack) = max(MarkFloor, Mark * stack.zoom)

        private fun dotRadius(stack: PlateStack) = max(DotFloor, Dot * stack.zoom)

        private fun textLeft(stack: PlateStack) = markRadius(stack) * 2 + MarkGap * stack.zoom.coerceAtMost(1f)
    }
}
