package dev.shibasis.reaktor.code.editor.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import dev.shibasis.reaktor.code.editor.CodeLanguage
import dev.shibasis.reaktor.code.editor.CodeViewer
import dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot
import dev.shibasis.reaktor.ui.machinesignal.LocalMachineSignalFonts
import dev.shibasis.reaktor.ui.machinesignal.MachineSignal
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalFonts
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSnapshot
import dev.shibasis.reaktor.ui.machinesignal.colors

val LocalMarkdownLinks = staticCompositionLocalOf<((MarkdownLink) -> Unit)?> { null }

internal class MarkdownLook(
    val fonts: MachineSignalFonts,
    val colors: MachineSignalColors,
    val open: (MarkdownLink) -> Unit,
) {
    val code = SpanStyle(
        fontFamily = fonts.mono,
        color = colors.source,
        background = colors.surfaceAlt.copy(alpha = 0.85f),
    )
    private val links = TextLinkStyles(
        SpanStyle(color = colors.source),
        hoveredStyle = SpanStyle(textDecoration = TextDecoration.Underline),
    )

    fun link(target: MarkdownLink): LinkAnnotation =
        LinkAnnotation.Clickable(target.destination, links) { open(target) }

    fun words(
        size: TextUnit,
        strong: Boolean = false,
        align: TextAlign = TextAlign.Start,
        color: Color = if (strong) colors.textStrong else colors.text,
    ) = TextStyle(
        color = color,
        fontFamily = fonts.ui,
        fontSize = size,
        textAlign = align,
        fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal,
        lineHeight = size * if (strong) 1.32f else 1.65f,
    )
}

private val Bold = SpanStyle(fontWeight = FontWeight.SemiBold)

private val Italic = SpanStyle(fontStyle = FontStyle.Italic)

private val Struck = SpanStyle(textDecoration = TextDecoration.LineThrough)

@Composable
internal fun rememberMarkdownLook(): MarkdownLook {
    val colors = MachineSignal.colors
    val fonts = (LocalThemeSnapshot.current as? MachineSignalSnapshot)?.fonts ?: LocalMachineSignalFonts.current
    val links = LocalMarkdownLinks.current
    val uri = LocalUriHandler.current
    return remember(colors, fonts, links, uri) {
        MarkdownLook(fonts, colors, links ?: { link: MarkdownLink -> openLink(link, uri) })
    }
}

private fun openLink(link: MarkdownLink, uri: UriHandler) {
    val target = when (link.kind) {
        MarkdownLinkKind.Web -> link.destination
        MarkdownLinkKind.File -> link.path?.takeIf { it.startsWith('/') }?.let { "file://$it" }
        MarkdownLinkKind.Fragment, MarkdownLinkKind.Unsafe -> null
    } ?: return
    runCatching { uri.openUri(target) }
}

internal fun markdownText(inlines: List<MarkdownInline>, look: MarkdownLook): AnnotatedString =
    buildAnnotatedString { markdown(inlines, look) }

private fun AnnotatedString.Builder.markdown(inlines: List<MarkdownInline>, look: MarkdownLook) {
    for (node in inlines) {
        when (node) {
            is MarkdownInline.Text -> append(node.text)
            is MarkdownInline.Code -> withStyle(look.code) { append(node.text) }
            is MarkdownInline.Strong -> withStyle(Bold) { markdown(node.children, look) }
            is MarkdownInline.Emphasis -> withStyle(Italic) { markdown(node.children, look) }
            is MarkdownInline.Strike -> withStyle(Struck) { markdown(node.children, look) }
            is MarkdownInline.Link -> withLink(look.link(node.target)) { markdown(node.children, look) }
            MarkdownInline.Break -> append('\n')
        }
    }
}

@Composable
internal fun MarkdownBlock(node: MarkdownNode, tag: String, look: MarkdownLook) {
    when (node) {
        is MarkdownNode.Heading -> Column(
            Modifier
                .fillMaxWidth()
                .padding(
                    top = when (node.level) {
                        1 -> MachineSignal.Space.s2
                        2 -> MachineSignal.Space.s4
                        else -> MachineSignal.Space.s2_5
                    },
                    bottom = if (node.level <= 2) MachineSignal.Space.s1_5 else MachineSignal.Space.s0_5,
                ),
            verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5),
        ) {
            MarkdownWords(node.text, look, look.words(headingSize(node.level), strong = true))
            if (node.level <= 2) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(MachineSignal.Stroke.hairline)
                        .background(if (node.level == 1) look.colors.line else look.colors.lineSubtle.copy(alpha = 0.65f)),
                )
            }
        }
        is MarkdownNode.Paragraph -> MarkdownWords(node.text, look, look.words(MachineSignal.Type.body))
        is MarkdownNode.Quote -> Row(
            Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .clip(RoundedCornerShape(topEnd = 6.dp, bottomEnd = 6.dp))
                .background(look.colors.surfaceAlt.copy(alpha = 0.45f)),
        ) {
            Box(Modifier.width(2.5.dp).fillMaxHeight().background(look.colors.line))
            Column(
                Modifier
                    .weight(1f)
                    .padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s2),
                verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5),
            ) {
                node.blocks.forEachIndexed { index, child -> MarkdownBlock(child, "$tag-$index", look) }
            }
        }
        is MarkdownNode.Items -> MarkdownItems(node, tag, look)
        is MarkdownNode.Code -> if (isDiagramLanguage(node.info)) {
            MarkdownDiagram(node.info, node.text, Modifier.fillMaxWidth(), tag = "$tag-diagram")
        } else {
            CodeViewer(node.text, Modifier.fillMaxWidth()
                .heightIn(min = MachineSignal.Editor.toolbarHeight, max = MachineSignal.Editor.toolbarHeight * 6)
                .height(MachineSignal.Editor.statusHeight * node.text.lines().size),
                language = CodeLanguage.forId(node.info), showGutter = false, tag = tag)
        }
        is MarkdownNode.Table -> MarkdownTable(node, look)
        MarkdownNode.Rule -> MarkdownRule(look)
    }
}

@Composable
private fun MarkdownRule(look: MarkdownLook) {
    Box(Modifier.fillMaxWidth().height(MachineSignal.Stroke.hairline).background(look.colors.line))
}

@Composable
private fun MarkdownWords(
    text: List<MarkdownInline>,
    look: MarkdownLook,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    val annotated = remember(text, look) { markdownText(text, look) }
    BasicText(annotated, modifier.fillMaxWidth(), style = style)
}

@Composable
private fun MarkdownItems(node: MarkdownNode.Items, tag: String, look: MarkdownLook) {
    val markerStyle = look.words(MachineSignal.Type.body, color = look.colors.textMuted)
    Column(
        Modifier.fillMaxWidth().padding(start = MachineSignal.Space.s1),
        verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2),
    ) {
        node.items.forEachIndexed { index, item ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(MachineSignal.Space.s2)) {
                BasicText(bullet(node.start, item.checked, index), style = markerStyle)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(MachineSignal.Space.s1_5)) {
                    item.blocks.forEachIndexed { at, child -> MarkdownBlock(child, "$tag-$index-$at", look) }
                }
            }
        }
    }
}

@Composable
private fun MarkdownTable(node: MarkdownNode.Table, look: MarkdownLook) {
    val frame = RoundedCornerShape(MachineSignal.Radius.control)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(frame)
            .border(MachineSignal.Stroke.hairline, look.colors.line, frame),
    ) {
        (listOf(node.head) + node.rows).forEachIndexed { index, row ->
            if (index > 0) MarkdownRule(look)
            val rowBackground = when {
                index == 0 -> look.colors.surfaceAlt
                index % 2 == 0 -> look.colors.surfaceAlt.copy(alpha = 0.28f)
                else -> Color.Transparent
            }
            Row(Modifier.fillMaxWidth().background(rowBackground)) {
                row.forEachIndexed { column, cell ->
                    val placement = align(node.align.getOrNull(column))
                    val style = look.words(MachineSignal.Type.body, strong = index == 0, align = placement)
                    val padded = Modifier
                        .weight(1f)
                        .padding(horizontal = MachineSignal.Space.s3, vertical = MachineSignal.Space.s2)
                    BasicText(markdownText(cell, look), padded, style = style)
                }
            }
        }
    }
}

private fun headingSize(level: Int): TextUnit = when (level) {
    1 -> MachineSignal.Type.title * 1.45f
    2 -> MachineSignal.Type.title * 1.15f
    3 -> MachineSignal.Type.body * 1.12f
    else -> MachineSignal.Type.body * 1.04f
}

private fun bullet(start: Int?, checked: Boolean?, index: Int): String = when {
    checked == true -> "☑"
    checked == false -> "☐"
    start != null -> "${start + index}."
    else -> "•"
}

private fun align(value: MarkdownAlign?): TextAlign = when (value) {
    MarkdownAlign.Center -> TextAlign.Center
    MarkdownAlign.End -> TextAlign.End
    else -> TextAlign.Start
}
