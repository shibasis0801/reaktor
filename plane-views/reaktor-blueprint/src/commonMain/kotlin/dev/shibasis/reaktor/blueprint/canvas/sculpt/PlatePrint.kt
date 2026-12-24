package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import dev.shibasis.reaktor.blueprint.BlueprintCardAlert
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.canvas.BlueprintType
import dev.shibasis.reaktor.blueprint.canvas.contrasting
import dev.shibasis.reaktor.blueprint.canvas.readableOn
import kotlin.math.min

/** Paints an icon at a place, a size and a colour. */
internal typealias PlateIcon = DrawScope.(ImageVector, Offset, Float, Color) -> Unit

/** The title a plate was painted with: where it lies and how tall its letters are. */
internal class PlateTitle(val box: Rect, val size: Float)

/** Paints the words of a plate or a page over its body. Everything it writes keeps the smallest readable size. */
internal class PlatePrint(
    type: BlueprintType,
    private val ink: SculptInk,
    private val card: Color,
    private val shelf: TextShelf,
    private val icon: PlateIcon,
) {
    private val title = TextKind(type, TitleSize, FontWeight.SemiBold, lead = 1.2f, indent = IconRoom)
    private val meta = TextKind(type, 12.5f)
    private val note = TextKind(type, 12.5f, FontWeight.Medium)
    private val rows = PlateRows(type, ink, shelf)

    /** Draws what a card says at [box]. Rows outside [seen] are left out. */
    fun DrawScope.draw(
        look: BlueprintCardLook,
        box: SculptBox,
        stack: PlateStack,
        seen: Rect,
        alpha: Float,
    ): PlateTitle? {
        var drawn: PlateTitle? = null
        clipRect(box.left, box.top, box.right, box.bottom) {
            drawn = heading(look, box, stack, alpha)
            footnotes(look, box, stack, alpha)
        }
        if (stack.page) with(rows) { draw(look, box, stack, seen, alpha) }
        return drawn
    }

    private fun DrawScope.heading(
        look: BlueprintCardLook,
        box: SculptBox,
        stack: PlateStack,
        alpha: Float,
    ): PlateTitle? {
        val left = box.left + stack.side
        val top = box.top + stack.top
        val room = box.width - stack.side * 2
        val line = if (title.floored(stack.zoom)) PlateStack.Line else title.size * TitleLead * stack.zoom
        val words = shelf.place(look.title, title, stack.zoom, room, min(stack.lines(line), TitleLines))
        val letters = title.height(stack.zoom)
        look.icon?.let { icon(it, Offset(left, top + (line - letters) / 2), letters, look.tone.copy(alpha = alpha)) }
        words ?: return null
        with(words) { draw(Offset(left, top), ink.strong, alpha) }
        lines(look, box, stack, top + words.height, alpha)
        return PlateTitle(Rect(left, top, left + words.width, top + words.height), letters)
    }

    /** The lines below a title: who made the source, then what a lens says about it. Each needs a whole line. */
    private fun DrawScope.lines(look: BlueprintCardLook, box: SculptBox, stack: PlateStack, from: Float, alpha: Float) {
        val left = box.left + stack.side
        val room = box.width - stack.side * 2
        val end = box.top + stack.wordsBottom + Slack
        var top = from + LineGap * stack.zoom
        fun line(text: String, kind: TextKind, color: Color) {
            val words = shelf.place(text, kind, stack.zoom, room)?.takeIf { top + it.height <= end } ?: return
            with(words) { draw(Offset(left, top), color, alpha) }
            top += words.height
        }
        line(look.subtitle, meta, ink.muted)
        look.eyebrow?.let { line(it, note, lerp(ink.muted, look.tone, 0.55f).readableOn(card, LineContrast)) }
    }

    /** What the card needs and opens, on one line, and what waits for the reader at its end. */
    private fun DrawScope.footnotes(look: BlueprintCardLook, box: SculptBox, stack: PlateStack, alpha: Float) {
        val middle = box.top + stack.footnotes
        val right = look.alert?.let { alert(it, box, stack, middle, alpha) } ?: (box.right - stack.side)
        val left = box.left + stack.side
        val texts = brief(look, stack, right - left)
        var at = left
        texts.forEachIndexed { index, (words, color) ->
            if (index > 0) at = separator(at, middle, stack, alpha)
            with(words) { draw(Offset(at, middle - words.height / 2), color, alpha) }
            at += words.width
        }
    }

    private fun DrawScope.separator(at: Float, middle: Float, stack: PlateStack, alpha: Float): Float {
        val dot = shelf.line(Separator, note, stack.zoom) ?: return at
        with(dot) { draw(Offset(at, middle - height / 2), ink.muted, alpha) }
        return at + dot.width
    }

    /** Footnotes in full where they fit, else their short forms, and as many of those as there is room for. */
    private fun brief(look: BlueprintCardLook, stack: PlateStack, room: Float): List<Pair<ShelvedText, Color>> {
        val notes = look.plate?.footnotes.orEmpty()
        if (notes.isEmpty()) return emptyList()
        fun laid(short: Boolean) = notes.mapNotNull { foot ->
            val words = shelf.line(if (short) foot.brief else foot.text, note, stack.zoom)
            words?.to(foot.color.readableOn(card, LineContrast))
        }
        val gap = shelf.line(Separator, note, stack.zoom)?.width ?: 0f
        fun wide(texts: List<Pair<ShelvedText, Color>>) =
            texts.sumOf { it.first.width.toDouble() } + gap * (texts.size - 1)
        val full = laid(short = false)
        if (wide(full) <= room) return full
        val short = laid(short = true)
        return (short.size downTo 1).map(short::take).firstOrNull { wide(it) <= room }.orEmpty()
    }

    /** A pill at the end of the line, or a dot where the pill would crowd out the words. Returns where it starts. */
    private fun DrawScope.alert(
        alert: BlueprintCardAlert,
        box: SculptBox,
        stack: PlateStack,
        middle: Float,
        alpha: Float,
    ): Float {
        val right = box.right - stack.side
        val fill = alert.color.copy(alpha = alpha)
        val words = shelf.line(alert.text, note, stack.zoom)
        val wide = (words?.width ?: 0f) + PillInset * 2
        if (words == null || wide > box.width * AlertShare) {
            drawCircle(fill, DotRadius, Offset(right - DotRadius, middle))
            return right - DotRadius * 2 - PillInset
        }
        val pill = Rect(right - wide, middle - words.height / 2, right, middle + words.height / 2)
        drawRoundRect(fill, pill.topLeft, pill.size, CornerRadius(pill.height / 2))
        with(words) { draw(Offset(pill.left + PillInset, pill.top), alert.color.contrasting(), alpha) }
        return pill.left - PillInset
    }

    private companion object {
        const val TitleSize = 19f
        const val TitleLead = 1.2f
        const val TitleLines = 3

        /** Room for the icon before a title's first word, counted in letters' heights. */
        const val IconRoom = 1.4f
        const val LineGap = 2f
        const val LineContrast = 4.5f
        const val Slack = 1f
        const val Separator = "\u00A0·\u00A0"
        const val AlertShare = 0.4f
        const val PillInset = 6f
        const val DotRadius = 3f
    }
}
