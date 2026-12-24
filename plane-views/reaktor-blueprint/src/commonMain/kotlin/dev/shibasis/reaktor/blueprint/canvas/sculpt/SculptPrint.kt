package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.shibasis.reaktor.blueprint.BlueprintCardAlert
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintEngine
import dev.shibasis.reaktor.blueprint.BlueprintRowLook
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.canvas.BlueprintType

/** Paints what a card says besides its title. All of it is secondary text, recorded once and faded by zoom. */
internal class SculptPrint(
    private val type: BlueprintType,
    private val ink: SculptInk,
    private val measure: (String, TextStyle, Float, Int) -> TextLayoutResult,
) {
    fun DrawScope.draw(card: Card, look: BlueprintCardLook, x: Float, y: Float) {
        val right = x + card.width.toFloat() - SculptSpec.TextRight
        val left = x + SculptSpec.TextLeft
        line(look.subtitle, ink.muted, left, y + SculptSpec.MetaTop, right - left)
        val alertRoom = look.alert?.let { CardSculptor.alertWidth(it.text) + 6f } ?: 0f
        look.eyebrow?.let { note ->
            val color = lerp(ink.muted, look.tone, 0.55f)
            line(note, color, left, y + SculptSpec.NoteTop, right - left - alertRoom, FontWeight.Medium)
        }
        look.alert?.let { alert(it, right + 4f, y + SculptSpec.AlertMiddle) }
        counts(card, look, x, y)
        if (look.rows.isNotEmpty()) rows(card, look.rows, x, y)
    }

    private fun DrawScope.line(
        text: String,
        color: Color,
        x: Float,
        top: Float,
        room: Float,
        weight: FontWeight = FontWeight.Normal,
    ) {
        if (text.isBlank() || room < 12f) return
        val style = type.style(SculptSpec.PrintSize.sp, color, weight = weight).copy(lineHeight = 15.sp)
        drawText(measure(text, style, room, 1), topLeft = Offset(x, top))
    }

    private fun DrawScope.alert(alert: BlueprintCardAlert, right: Float, middle: Float) {
        val onAlert = if (alert.color.luminance() > 0.42f) Color.Black.copy(alpha = 0.86f) else Color.White
        val text = measure(alert.text, type.style(10.5.sp, onAlert, weight = FontWeight.SemiBold), 120f, 1)
        val width = CardSculptor.alertWidth(alert.text)
        drawText(text, topLeft = Offset(right - width / 2 - text.size.width / 2f, middle - text.size.height / 2f))
    }

    /** Beside each port of a closed card: how many wires it gathers. */
    private fun DrawScope.counts(card: Card, look: BlueprintCardLook, x: Float, y: Float) {
        val headerBottom = card.pinHeader + SculptSpec.HeaderRows * BlueprintEngine.RowHeight
        card.pins.forEachIndexed { at, pin ->
            val port = look.pins.getOrNull(at)?.takeIf { it.connected && it.text.isNotEmpty() } ?: return@forEachIndexed
            if (pin.y > headerBottom) return@forEachIndexed
            val text = measure(port.text, type.style(9.5.sp, ink.muted, weight = FontWeight.Medium), 40f, 1)
            val far = card.width.toFloat() - SculptSpec.CountInset - text.size.width
            val left = x + if (pin.provides) far else SculptSpec.CountInset
            drawText(text, topLeft = Offset(left, y + pin.y.toFloat() - text.size.height / 2f))
        }
    }

    private fun DrawScope.rows(card: Card, rows: List<BlueprintRowLook>, x: Float, y: Float) {
        val height = BlueprintEngine.RowHeight.toFloat()
        val first = y + card.pinHeader.toFloat() + SculptSpec.HeaderRows * height
        val width = card.width.toFloat()
        drawRect(ink.line, Offset(x + RowInset, first - 5f), Size(width - RowInset * 2, 1f))
        rows.forEachIndexed { at, row ->
            val top = first + at * height
            if (row.content.selected) {
                val fill = ink.accent.copy(alpha = 0.18f)
                drawRoundRect(fill, Offset(x + 10f, top), Size(width - 20f, height), CornerRadius(4f))
            }
            if (row.content.filled) drawCircle(row.content.color, 2.5f, Offset(x + RowInset + 2f, top + height / 2))
            val style = type.style(11.5.sp, row.content.textColor).copy(lineHeight = 15.sp)
            val text = measure(row.content.text, style, width - RowInset * 2 - RowIndent, 1)
            drawText(text, topLeft = Offset(x + RowInset + RowIndent, top + (height - text.size.height) / 2))
        }
    }

    private companion object {
        const val RowInset = 18f
        const val RowIndent = 10f
    }
}

/** The text colours of a sculpted card. */
internal class SculptInk(val strong: Color, val muted: Color, val line: Color, val accent: Color)
