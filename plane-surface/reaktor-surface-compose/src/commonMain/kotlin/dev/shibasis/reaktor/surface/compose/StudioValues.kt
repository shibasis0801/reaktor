package dev.shibasis.reaktor.surface.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs

data class Spread(val name: String, val spacing: Dp)

object StudioValues {
    val Alignments: Map<String, Alignment> = linkedMapOf(
        "TopStart" to Alignment.TopStart, "TopCenter" to Alignment.TopCenter, "TopEnd" to Alignment.TopEnd,
        "CenterStart" to Alignment.CenterStart, "Center" to Alignment.Center, "CenterEnd" to Alignment.CenterEnd,
        "BottomStart" to Alignment.BottomStart, "BottomCenter" to Alignment.BottomCenter, "BottomEnd" to Alignment.BottomEnd,
    )

    val Horizontal: Map<String, Alignment.Horizontal> =
        linkedMapOf("Start" to Alignment.Start, "CenterHorizontally" to Alignment.CenterHorizontally, "End" to Alignment.End)

    val Vertical: Map<String, Alignment.Vertical> =
        linkedMapOf("Top" to Alignment.Top, "CenterVertically" to Alignment.CenterVertically, "Bottom" to Alignment.Bottom)

    val Weights: Map<String, FontWeight> = linkedMapOf(
        "Thin" to FontWeight.Thin, "ExtraLight" to FontWeight.ExtraLight, "Light" to FontWeight.Light, "Normal" to FontWeight.Normal,
        "Medium" to FontWeight.Medium, "SemiBold" to FontWeight.SemiBold, "Bold" to FontWeight.Bold, "ExtraBold" to FontWeight.ExtraBold,
        "Black" to FontWeight.Black,
    )

    val TextAligns: Map<String, TextAlign> = linkedMapOf(
        "Start" to TextAlign.Start, "Center" to TextAlign.Center, "End" to TextAlign.End, "Justify" to TextAlign.Justify,
        "Left" to TextAlign.Left, "Right" to TextAlign.Right, "Unspecified" to TextAlign.Unspecified,
    )

    val Overflows: Map<String, TextOverflow> = linkedMapOf(
        "Clip" to TextOverflow.Clip, "Ellipsis" to TextOverflow.Ellipsis, "Visible" to TextOverflow.Visible,
        "StartEllipsis" to TextOverflow.StartEllipsis, "MiddleEllipsis" to TextOverflow.MiddleEllipsis,
    )

    val Scales: Map<String, ContentScale> = linkedMapOf(
        "Fit" to ContentScale.Fit, "Crop" to ContentScale.Crop, "FillBounds" to ContentScale.FillBounds, "FillWidth" to ContentScale.FillWidth,
        "FillHeight" to ContentScale.FillHeight, "Inside" to ContentScale.Inside, "None" to ContentScale.None,
    )

    val Capitalizations: Map<String, KeyboardCapitalization> = linkedMapOf(
        "Unspecified" to KeyboardCapitalization.Unspecified, "None" to KeyboardCapitalization.None, "Characters" to KeyboardCapitalization.Characters,
        "Words" to KeyboardCapitalization.Words, "Sentences" to KeyboardCapitalization.Sentences,
    )

    val AutoCorrections: Map<String, Boolean?> = linkedMapOf("Unspecified" to null, "On" to true, "Off" to false)

    val KeyboardTypes: Map<String, KeyboardType> = linkedMapOf(
        "Unspecified" to KeyboardType.Unspecified, "Text" to KeyboardType.Text, "Ascii" to KeyboardType.Ascii, "Number" to KeyboardType.Number,
        "Decimal" to KeyboardType.Decimal, "Phone" to KeyboardType.Phone, "Uri" to KeyboardType.Uri, "Email" to KeyboardType.Email,
        "Password" to KeyboardType.Password, "NumberPassword" to KeyboardType.NumberPassword,
    )

    val ImeActions: Map<String, ImeAction> = linkedMapOf(
        "Unspecified" to ImeAction.Unspecified, "Default" to ImeAction.Default, "None" to ImeAction.None, "Go" to ImeAction.Go,
        "Search" to ImeAction.Search, "Send" to ImeAction.Send, "Previous" to ImeAction.Previous, "Next" to ImeAction.Next, "Done" to ImeAction.Done,
    )

    val Spreads: List<String> = listOf("Start", "Center", "End", "SpaceBetween", "SpaceAround", "SpaceEvenly")

    val Layouts: List<String> = listOf("Column", "Row", "Box")

    val Cross: List<String> = listOf("Start", "Center", "End")

    fun cross(alignment: Alignment.Horizontal): String = when (alignment) {
        Alignment.CenterHorizontally -> "Center"
        Alignment.End -> "End"
        else -> "Start"
    }

    fun cross(alignment: Alignment.Vertical): String = when (alignment) {
        Alignment.CenterVertically -> "Center"
        Alignment.Bottom -> "End"
        else -> "Start"
    }

    fun horizontalOf(name: String): Alignment.Horizontal = when (name) {
        "Center" -> Alignment.CenterHorizontally
        "End" -> Alignment.End
        else -> Alignment.Start
    }

    fun verticalOf(name: String): Alignment.Vertical = when (name) {
        "Center" -> Alignment.CenterVertically
        "End" -> Alignment.Bottom
        else -> Alignment.Top
    }

    fun crossKotlin(name: String, vertical: Boolean): String =
        "Alignment." + if (vertical) nameOf(horizontalOf(name), Horizontal) else nameOf(verticalOf(name), Vertical)

    fun <T> nameOf(value: T, options: Map<String, T>): String? = options.entries.firstOrNull { it.value == value }?.key

    fun alignmentName(value: Any?): String? = when (value) {
        is Alignment -> nameOf(value, Alignments)
        is Alignment.Horizontal -> nameOf(value, Horizontal)
        is Alignment.Vertical -> nameOf(value, Vertical)
        else -> null
    }

    fun color(value: Color): String = if (value == Color.Unspecified) "" else TokenText.write(value).orEmpty()

    fun color(text: String): Color? = if (text.isBlank()) Color.Unspecified else TokenText.read(text, Color.Black) as? Color

    fun shape(shape: Shape): String? = when {
        shape === RectangleShape -> "Rectangle"
        shape is RoundedCornerShape -> corners(shape)?.let { if (it.all { corner -> corner == "50%" }) "Circle" else "Rounded(${it.compact()})" }
        shape is CutCornerShape -> corners(shape)?.let { "Cut(${it.compact()})" }
        else -> null
    }

    fun shape(text: String): Shape? {
        val trimmed = text.trim()
        if (trimmed == "Rectangle") return RectangleShape
        if (trimmed == "Circle") return CircleShape
        val match = ShapePattern.matchEntire(trimmed) ?: return null
        val corners = match.groupValues[2].split(',').map { corner(it.trim()) ?: return null }
        val four = when (corners.size) {
            1 -> List(4) { corners[0] }
            4 -> corners
            else -> return null
        }
        return if (match.groupValues[1] == "Cut") CutCornerShape(four[0], four[1], four[2], four[3]) else RoundedCornerShape(four[0], four[1], four[2], four[3])
    }

    fun shapeKotlin(text: String): String {
        val trimmed = text.trim()
        if (trimmed == "Rectangle") return "RectangleShape"
        if (trimmed == "Circle") return "CircleShape"
        val match = ShapePattern.matchEntire(trimmed) ?: return trimmed
        val type = if (match.groupValues[1] == "Cut") "CutCornerShape" else "RoundedCornerShape"
        val corners = match.groupValues[2].split(',').map(String::trim)
        if (corners.size != 1 && corners.size != 4 || corners.any { corner(it) == null }) return "RectangleShape"
        if (corners.size == 1) return "$type(${cornerKotlin(corners[0], bare = true)})"
        val names = listOf("topStart", "topEnd", "bottomEnd", "bottomStart")
        return "$type(" + corners.mapIndexed { index, corner ->
            "${names[index]} = ${cornerKotlin(corner, bare = false)}"
        }.joinToString(", ") + ")"
    }

    internal fun clampShapeCorners(text: String): String {
        val match = ShapePattern.matchEntire(text.trim()) ?: return text
        val corners = match.groupValues[2].split(',').map { part ->
            val corner = part.trim()
            val percent = corner.takeIf { it.endsWith("%") }?.let(::cornerPercent)
            percent?.let { "${TokenText.write(it.coerceIn(0f, 100f))}%" } ?: corner
        }
        return "${match.groupValues[1]}(${corners.joinToString(",")})"
    }

    fun kotlin(type: FieldType, text: String): String = when {
        type == FieldType.Text -> "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
        text.isBlank() -> if (type == FieldType.Color) "Color.Unspecified" else "Unspecified"
        token(text.trim()) -> text.trim()
        type == FieldType.Color -> color(text)?.let { "Color(0x${TokenText.write(it).orEmpty().removePrefix("#")})" } ?: "Color.Unspecified"
        type == FieldType.Shape -> shapeKotlin(text)
        type == FieldType.Size -> number(text, "dp") ?: number(text, "sp") ?: number(text, "em")
            ?: text.trim().toFloatOrNull()?.takeIf { it.isFinite() }?.let { "${TokenText.write(it)}.dp" } ?: "Dp.Unspecified"
        type == FieldType.Number || type == FieldType.Fraction -> text.trim().toFloatOrNull()?.takeIf { it.isFinite() }?.let { "${TokenText.write(it)}f" } ?: "0f"
        else -> text
    }

    fun spread(arrangement: Arrangement.Vertical): Spread = spreadOf(arrangement.spacing) { total ->
        IntArray(2).also { out -> with(arrangement) { Plain.arrange(total, Probe, out) } }
    }

    fun spread(arrangement: Arrangement.Horizontal): Spread = spreadOf(arrangement.spacing) { total ->
        IntArray(2).also { out -> with(arrangement) { Plain.arrange(total, Probe, LayoutDirection.Ltr, out) } }
    }

    fun vertical(spread: String, spacing: Dp): Arrangement.Vertical = when (spread) {
        "Center" -> if (spacing > 0.dp) Arrangement.spacedBy(spacing, Alignment.CenterVertically) else Arrangement.Center
        "End" -> if (spacing > 0.dp) Arrangement.spacedBy(spacing, Alignment.Bottom) else Arrangement.Bottom
        "SpaceBetween" -> Arrangement.SpaceBetween
        "SpaceAround" -> Arrangement.SpaceAround
        "SpaceEvenly" -> Arrangement.SpaceEvenly
        else -> if (spacing > 0.dp) Arrangement.spacedBy(spacing) else Arrangement.Top
    }

    fun horizontal(spread: String, spacing: Dp): Arrangement.Horizontal = when (spread) {
        "Center" -> if (spacing > 0.dp) Arrangement.spacedBy(spacing, Alignment.CenterHorizontally) else Arrangement.Center
        "End" -> if (spacing > 0.dp) Arrangement.spacedBy(spacing, Alignment.End) else Arrangement.End
        "SpaceBetween" -> Arrangement.SpaceBetween
        "SpaceAround" -> Arrangement.SpaceAround
        "SpaceEvenly" -> Arrangement.SpaceEvenly
        else -> if (spacing > 0.dp) Arrangement.spacedBy(spacing) else Arrangement.Start
    }

    fun arrangementKotlin(spread: String, spacing: String, vertical: Boolean): String {
        val gap = spacing.takeIf(::token) ?: number(spacing, "dp")?.takeIf { (TokenText.read(spacing, 0.dp) as? Dp ?: 0.dp) > 0.dp }
        val start = if (vertical) "Top" else "Start"
        val end = if (vertical) "Bottom" else "End"
        val center = if (vertical) "CenterVertically" else "CenterHorizontally"
        return when (spread) {
            "Center" -> gap?.let { "Arrangement.spacedBy($it, Alignment.$center)" } ?: "Arrangement.Center"
            "End" -> gap?.let { "Arrangement.spacedBy($it, Alignment.$end)" } ?: "Arrangement.$end"
            "SpaceBetween", "SpaceAround", "SpaceEvenly" -> "Arrangement.$spread"
            else -> gap?.let { "Arrangement.spacedBy($it)" } ?: "Arrangement.$start"
        }
    }

    fun crossed(alignment: Alignment.Horizontal): Alignment.Vertical = when (alignment) {
        Alignment.CenterHorizontally -> Alignment.CenterVertically
        Alignment.End -> Alignment.Bottom
        else -> Alignment.Top
    }

    fun crossed(alignment: Alignment.Vertical): Alignment.Horizontal = when (alignment) {
        Alignment.CenterVertically -> Alignment.CenterHorizontally
        Alignment.Bottom -> Alignment.End
        else -> Alignment.Start
    }

    fun boxed(alignment: Alignment.Horizontal): Alignment = when (alignment) {
        Alignment.CenterHorizontally -> Alignment.TopCenter
        Alignment.End -> Alignment.TopEnd
        else -> Alignment.TopStart
    }

    fun boxed(alignment: Alignment.Vertical): Alignment = when (alignment) {
        Alignment.CenterVertically -> Alignment.CenterStart
        Alignment.Bottom -> Alignment.BottomStart
        else -> Alignment.TopStart
    }

    private fun spreadOf(spacing: Dp, probe: (Int) -> IntArray): Spread {
        val base = maxOf(100, spacing.value.takeIf { it.isFinite() }?.toInt()?.coerceIn(0, Int.MAX_VALUE - 200)?.plus(100) ?: 100)
        val small = probe(base)
        val large = probe(base + 100)
        val name = when {
            small[0] == 0 && large[0] == 0 && small[1] == large[1] -> "Start"
            small[0] == 0 && large[0] == 0 -> "SpaceBetween"
            small[1] == base - 10 && large[1] == base + 90 -> "End"
            large[0] - small[0] == 50 && large[1] - small[1] == 50 -> "Center"
            small[0] == 20 -> "SpaceAround"
            small[0] in 26..27 -> "SpaceEvenly"
            else -> "Start"
        }
        return Spread(name, if (name.startsWith("Space")) 0.dp else spacing)
    }

    private val Plain: Density = Density(1f)

    private val Probe = intArrayOf(10, 10)

    private val ShapePattern = Regex("""(Rounded|Cut)\(([^)]*)\)""")

    private fun corners(shape: CornerBasedShape): List<String>? =
        listOf(shape.topStart, shape.topEnd, shape.bottomEnd, shape.bottomStart).map { corner(it) ?: return null }

    private fun corner(size: CornerSize): String? {
        val small = size.toPx(Size(100f, 100f), Plain)
        val large = size.toPx(Size(200f, 200f), Plain)
        return when {
            abs(large - small) < .01f -> "${TokenText.write(small)}dp"
            abs(large - 2 * small) < .01f -> "${TokenText.write(small)}%"
            else -> null
        }
    }

    private fun corner(text: String): CornerSize? = when {
        text.endsWith("%") -> cornerPercent(text)?.takeIf { it in 0f..100f }?.let { percent ->
            if (percent % 1f == 0f) CornerSize(percent.toInt()) else object : CornerSize {
                override fun toPx(shapeSize: Size, density: Density): Float = shapeSize.minDimension * (percent / 100f)
            }
        }
        else -> text.removeSuffix("dp").trim().toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f }?.let { CornerSize(it.dp) }
    }

    private fun cornerKotlin(corner: String, bare: Boolean): String {
        if (!corner.endsWith("%")) return number(corner, "dp")?.let { if (bare) it else "CornerSize($it)" }
            ?: corner.toFloatOrNull()?.let { if (bare) "${TokenText.write(it)}.dp" else "CornerSize(${TokenText.write(it)}.dp)" } ?: "CornerSize(0.dp)"
        val percent = cornerPercent(corner) ?: return "CornerSize(0.dp)"
        if (percent % 1f == 0f) return if (bare) percent.toInt().toString() else "CornerSize(${percent.toInt()})"
        return "object : CornerSize { override fun toPx(shapeSize: androidx.compose.ui.geometry.Size, density: androidx.compose.ui.unit.Density): Float = shapeSize.minDimension * (${TokenText.write(percent)}f / 100f) }"
    }

    private fun cornerPercent(text: String): Float? =
        text.removeSuffix("%").trim().toFloatOrNull()?.takeIf { it.isFinite() }

    private fun List<String>.compact(): String = if (distinct().size == 1) first() else joinToString(",")

    fun token(text: String): Boolean = Regex("""[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)+""").matches(text.trim())

    private fun number(text: String, unit: String): String? =
        text.trim().takeIf { it.endsWith(unit) }?.removeSuffix(unit)?.trim()?.removeSuffix(".")?.toFloatOrNull()?.takeIf { it.isFinite() }?.let { "${TokenText.write(it)}.$unit" }
}
