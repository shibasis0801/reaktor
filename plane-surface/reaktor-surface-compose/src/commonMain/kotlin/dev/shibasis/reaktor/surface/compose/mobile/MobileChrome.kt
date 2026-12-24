package dev.shibasis.reaktor.surface.compose.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.surface.FeedbackCue
import dev.shibasis.reaktor.surface.Fill
import dev.shibasis.reaktor.surface.Glyph
import dev.shibasis.reaktor.surface.Glyphs
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.Line
import dev.shibasis.reaktor.surface.Type
import dev.shibasis.reaktor.surface.compose.Icon
import dev.shibasis.reaktor.surface.compose.LocalCuePlayer
import dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot
import dev.shibasis.reaktor.surface.compose.Text
import dev.shibasis.reaktor.surface.compose.color

const val MobileNavBarHeightDp = 64
const val MobileNavRailWidthDp = 78
const val MobileRailBreakpointDp = 720
const val MobileToolbarHeightDp = 52
const val MinTouchTargetDp = 48

private val PillShape = RoundedCornerShape(percent = 50)
private val ItemShape = RoundedCornerShape(12.dp)

@Immutable
data class NavTabItem<T>(
    val key: T,
    val label: String,
    val glyph: Glyph,
    val badgeCount: Int = 0,
    val alertDot: Boolean = false,
    val enabled: Boolean = true,
    val testTag: String? = null,
)

@Immutable
data class ContextPillModel(
    val title: String,
    val subtitle: String? = null,
    val alertInk: Ink? = null,
    val leadingGlyph: Glyph? = null,
    val contentDescription: String? = null,
)

/**
 * Full-width 64dp bottom navigation bar with a subtle top rule and alert-only badges/dots.
 * Items share width equally and respect the 48dp minimum touch target.
 */
@Composable
fun <T> NavBar(
    items: List<NavTabItem<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    insets: WindowInsets = WindowInsets.systemBars.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
) {
    val schema = LocalThemeSnapshot.current.schema
    val cue = LocalCuePlayer.current
    Column(
        modifier
            .fillMaxWidth()
            .background(schema.fill(Fill.Surface).color),
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(schema.line(Line.Subtle).color))
        Row(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(insets)
                .defaultMinSize(minHeight = MobileNavBarHeightDp.dp)
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items.forEach { item ->
                val isSelected = item.key == selected
                NavDestinationCell(
                    item = item,
                    selected = isSelected,
                    onClick = {
                        if (!isSelected) {
                            cue(FeedbackCue.Selection)
                            onSelect(item.key)
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * 78dp side navigation rail for tablet/landscape layouts (intended for widths >= 720dp).
 */
@Composable
fun <T> NavRail(
    items: List<NavTabItem<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    header: (@Composable () -> Unit)? = null,
) {
    val schema = LocalThemeSnapshot.current.schema
    val cue = LocalCuePlayer.current
    Row(
        modifier
            .width(MobileNavRailWidthDp.dp)
            .fillMaxHeight()
            .background(schema.fill(Fill.Surface).color),
    ) {
        Column(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(horizontal = 6.dp, vertical = 12.dp)
                .selectableGroup(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            header?.invoke()
            items.forEach { item ->
                val isSelected = item.key == selected
                NavDestinationCell(
                    item = item,
                    selected = isSelected,
                    onClick = {
                        if (!isSelected) {
                            cue(FeedbackCue.Selection)
                            onSelect(item.key)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(schema.line(Line.Subtle).color))
    }
}

@Composable
private fun <T> NavDestinationCell(
    item: NavTabItem<T>,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val schema = LocalThemeSnapshot.current.schema
    val tint = if (selected) Ink.Accent else Ink.Muted
    val bg = if (selected) schema.fill(Fill.AccentSoft).color else schema.fill(Fill.Surface).color
    val tagged = item.testTag?.let { modifier.testTag(it) } ?: modifier
    Column(
        tagged
            .defaultMinSize(minWidth = MinTouchTargetDp.dp, minHeight = 56.dp)
            .clip(ItemShape)
            .background(bg)
            .alpha(if (item.enabled) 1f else 0.45f)
            .selectable(selected = selected, enabled = item.enabled, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        NavIconWithAlert(item = item, tint = tint)
        Text(
            text = item.label,
            role = if (selected) Type.Caption.strong else Type.Caption,
            ink = tint,
            lines = 1,
        )
    }
}

@Composable
private fun <T> NavIconWithAlert(item: NavTabItem<T>, tint: Ink) {
    val schema = LocalThemeSnapshot.current.schema
    Box(contentAlignment = Alignment.TopEnd) {
        Icon(glyph = item.glyph, modifier = Modifier.size(20.dp), ink = tint)
        when {
            item.badgeCount > 0 -> {
                val label = if (item.badgeCount > 99) "99+" else item.badgeCount.toString()
                Box(
                    Modifier
                        .clip(PillShape)
                        .background(schema.ink(Ink.Danger).color)
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, role = Type.Micro.strong, ink = Ink.OnAccent, lines = 1)
                }
            }

            item.alertDot -> {
                Box(
                    Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(schema.ink(Ink.Warn).color),
                )
            }
        }
    }
}

/**
 * 52dp top toolbar hosting a leading context area and optional trailing actions.
 */
@Composable
fun Toolbar(
    leading: @Composable RowScope.() -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val schema = LocalThemeSnapshot.current.schema
    Column(modifier.fillMaxWidth().background(schema.fill(Fill.Surface).color)) {
        Row(
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = MobileToolbarHeightDp.dp)
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = leading,
            )
            if (trailing != null) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    content = trailing,
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(schema.line(Line.Subtle).color))
    }
}

/**
 * Interactive context selector pill sized to at least 48dp height with optional status indicator.
 */
@Composable
fun ContextPill(
    model: ContextPillModel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val schema = LocalThemeSnapshot.current.schema
    val description = model.contentDescription ?: buildString {
        append(model.title)
        if (!model.subtitle.isNullOrBlank()) append(", ").append(model.subtitle)
    }
    Row(
        modifier
            .defaultMinSize(minWidth = MinTouchTargetDp.dp, minHeight = MinTouchTargetDp.dp)
            .clip(PillShape)
            .background(schema.fill(Fill.Raised).color)
            .border(1.dp, schema.line(Line.Subtle).color, PillShape)
            .semantics { contentDescription = description }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        model.alertInk?.let { ink ->
            Box(Modifier.size(8.dp).clip(CircleShape).background(schema.ink(ink).color))
        }
        model.leadingGlyph?.let { glyph ->
            Icon(glyph = glyph, modifier = Modifier.size(16.dp), ink = Ink.Muted)
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(model.title, role = Type.Label.strong, ink = Ink.Strong, lines = 1)
            if (!model.subtitle.isNullOrBlank()) {
                Text(model.subtitle, role = Type.Micro, ink = Ink.Muted, lines = 1)
            }
        }
        Icon(glyph = Glyphs.ChevronDown, modifier = Modifier.size(14.dp), ink = Ink.Muted)
    }
}
