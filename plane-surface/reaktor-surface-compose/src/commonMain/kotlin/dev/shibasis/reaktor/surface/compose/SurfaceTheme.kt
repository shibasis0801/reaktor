package dev.shibasis.reaktor.surface.compose

import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.shibasis.reaktor.surface.FeedbackCue
import dev.shibasis.reaktor.surface.KeyConvention
import dev.shibasis.reaktor.surface.ThemeSnapshot

object BareTheme : ThemeSnapshot {
    override val id = "bare"
}

open class AppearanceKey<A : Any>(val name: String, val default: A) {
    infix fun provides(appearance: A): AppearanceEntry<A> = AppearanceEntry(this, appearance)
    override fun toString() = "AppearanceKey($name)"
}

class AppearanceEntry<A : Any> internal constructor(val key: AppearanceKey<A>, val appearance: A)

@Immutable
class Appearances internal constructor(private val entries: Map<AppearanceKey<*>, Any>) {
    @Suppress("UNCHECKED_CAST")
    operator fun <A : Any> get(key: AppearanceKey<A>): A = entries[key] as A? ?: key.default
    operator fun plus(entry: AppearanceEntry<*>): Appearances = Appearances(entries + (entry.key to entry.appearance))
    operator fun plus(other: Appearances): Appearances = Appearances(entries + other.entries)
    operator fun contains(key: AppearanceKey<*>): Boolean = key in entries
    override fun equals(other: Any?): Boolean = other is Appearances && other.entries == entries
    override fun hashCode(): Int = entries.hashCode()
}

// Each key is an object of its own, not a field of this one. A web build drops a class nothing
// reads, but never a field of a class it keeps, so as fields the first key read kept all of them,
// every Bare default and all the code those defaults draw: a page drawing four components
// carried the rest (about 210 KB of script, 40 KB compressed).
object Appearance {
    object Button : AppearanceKey<ButtonAppearance>("button", BareButton)
    object Switch : AppearanceKey<SwitchAppearance>("switch", BareSwitch)
    object Radio : AppearanceKey<ItemAppearance>("radio", BareRadio)
    object Tab : AppearanceKey<ItemAppearance>("tab", BareTab)
    object Chip : AppearanceKey<ItemAppearance>("chip", BareChip)
    object MenuPanel : AppearanceKey<PanelAppearance>("menuPanel", BarePanel)
    object MenuItem : AppearanceKey<ButtonAppearance>("menuItem", BareButton)
    object Dialog : AppearanceKey<PanelAppearance>("dialog", BarePanel)
    object Sheet : AppearanceKey<PanelAppearance>("sheet", BarePanel)
    object Field : AppearanceKey<FieldAppearance>("field", BareField)
    object Toast : AppearanceKey<ToastAppearance>("toast", BareToast)
    object Checkbox : AppearanceKey<CheckboxAppearance>("checkbox", BareCheckbox)
    object Progress : AppearanceKey<ProgressAppearance>("progress", BareProgress)
    object ListRow : AppearanceKey<ListRowAppearance>("listRow", BareListRow)
    object Separator : AppearanceKey<SeparatorAppearance>("separator", BareSeparator)
    object Tooltip : AppearanceKey<TooltipAppearance>("tooltip", BareTooltip)
    object Popover : AppearanceKey<PanelAppearance>("popover", BarePanel)
    object Command : AppearanceKey<CommandAppearance>("command", BareCommand)
    object StateView : AppearanceKey<StateViewAppearance>("stateView", BareStateView)
    object Badge : AppearanceKey<BadgeAppearance>("badge", BareBadge)
    object Sparkline : AppearanceKey<SparklineAppearance>("sparkline", BareSparkline)
    object Bars : AppearanceKey<BarsAppearance>("bars", BareBars)
    object RangeBar : AppearanceKey<RangeBarAppearance>("rangeBar", BareRangeBar)
    object Row : AppearanceKey<RowAppearance>("row", BareRow)
    object Splitter : AppearanceKey<SplitterAppearance>("splitter", BareSplitter)
    object DocumentTab : AppearanceKey<ItemAppearance>("documentTab", BareTab)
    object TabClose : AppearanceKey<ButtonAppearance>("tabClose", BareTabClose)
    object TableRow : AppearanceKey<RowAppearance>("tableRow", BareRow)
    object TableHeader : AppearanceKey<TableHeaderAppearance>("tableHeader", BareTableHeader)
    object Scrollbar : AppearanceKey<ScrollbarAppearance>("scrollbar", BareScrollbar)
    object Island : AppearanceKey<IslandAppearance>("island", BareIsland)
    object Text : AppearanceKey<TextAppearance>("text", BareText)
    object Icon : AppearanceKey<IconAppearance>("icon", BareIcon)
    object Bar : AppearanceKey<BarAppearance>("bar", BareBar)
    object Section : AppearanceKey<SectionAppearance>("section", BareSection)
    object Property : AppearanceKey<PropertyAppearance>("property", BareProperty)
    object Metric : AppearanceKey<MetricAppearance>("metric", BareMetric)
    object Finding : AppearanceKey<FindingAppearance>("finding", BareFinding)
    object NavigationBar : AppearanceKey<NavigationBarAppearance>("navigationBar", BareNavigationBar)
    object NavigationItem : AppearanceKey<ItemAppearance>("navigationItem", BareNavigationItem)
    object DatePicker : AppearanceKey<DatePickerAppearance>("datePicker", BareDatePicker)
    object Slider : AppearanceKey<SliderAppearance>("slider", BareSlider)
    object PullToRefresh : AppearanceKey<PullToRefreshAppearance>("pullToRefresh", BarePullToRefresh)
    object PrimaryButton : AppearanceKey<ButtonAppearance>("primaryButton", SchemaPrimaryButton)
    object QuietButton : AppearanceKey<ButtonAppearance>("quietButton", SchemaQuietButton)
    object DangerButton : AppearanceKey<ButtonAppearance>("dangerButton", SchemaDangerButton)
    object IconButton : AppearanceKey<ButtonAppearance>("iconButton", SchemaIconButton)
    object SearchField : AppearanceKey<FieldAppearance>("searchField", SchemaSearchField)
    object ComposerField : AppearanceKey<FieldAppearance>("composerField", SchemaComposerField)
    object NakedField : AppearanceKey<FieldAppearance>("nakedField", SchemaNakedField)
    object Card : AppearanceKey<CardAppearance>("card", SchemaCard)
    object RaisedCard : AppearanceKey<CardAppearance>("raisedCard", SchemaRaisedCard)
    object InsetCard : AppearanceKey<CardAppearance>("insetCard", SchemaInsetCard)
    object TopBar : AppearanceKey<BarAppearance>("topBar", SchemaTopBar)
    object BottomBar : AppearanceKey<BarAppearance>("bottomBar", SchemaBottomBar)
    object StripStateView : AppearanceKey<StateViewAppearance>("stripStateView", SchemaStripStateView)
    object SegmentItem : AppearanceKey<ItemAppearance>("segmentItem", SchemaSegmentItem)
    object ChipItem : AppearanceKey<ItemAppearance>("chipItem", SchemaChipItem)
    object OkBadge : AppearanceKey<BadgeAppearance>("okBadge", SchemaOkBadge)
    object WarnBadge : AppearanceKey<BadgeAppearance>("warnBadge", SchemaWarnBadge)
    object DangerBadge : AppearanceKey<BadgeAppearance>("dangerBadge", SchemaDangerBadge)
}

fun Appearances(vararg entries: AppearanceEntry<*>): Appearances =
    Appearances(entries.associate { it.key to it.appearance })

fun Appearances(
    button: ButtonAppearance = BareButton,
    switch: SwitchAppearance = BareSwitch,
    radio: ItemAppearance = BareRadio,
    tab: ItemAppearance = BareTab,
    chip: ItemAppearance = BareChip,
    menuPanel: PanelAppearance = BarePanel,
    menuItem: ButtonAppearance = BareButton,
    dialog: PanelAppearance = BarePanel,
    sheet: PanelAppearance = BarePanel,
    field: FieldAppearance = BareField,
    toast: ToastAppearance = BareToast,
    checkbox: CheckboxAppearance = BareCheckbox,
    progress: ProgressAppearance = BareProgress,
    listRow: ListRowAppearance = BareListRow,
): Appearances = Appearances(
    mapOf(
        Appearance.Button to button,
        Appearance.Switch to switch,
        Appearance.Radio to radio,
        Appearance.Tab to tab,
        Appearance.Chip to chip,
        Appearance.MenuPanel to menuPanel,
        Appearance.MenuItem to menuItem,
        Appearance.Dialog to dialog,
        Appearance.Sheet to sheet,
        Appearance.Field to field,
        Appearance.Toast to toast,
        Appearance.Checkbox to checkbox,
        Appearance.Progress to progress,
        Appearance.ListRow to listRow,
    ),
)

val Appearances.button: ButtonAppearance get() = this[Appearance.Button]
val Appearances.switch: SwitchAppearance get() = this[Appearance.Switch]
val Appearances.radio: ItemAppearance get() = this[Appearance.Radio]
val Appearances.tab: ItemAppearance get() = this[Appearance.Tab]
val Appearances.chip: ItemAppearance get() = this[Appearance.Chip]
val Appearances.menuPanel: PanelAppearance get() = this[Appearance.MenuPanel]
val Appearances.menuItem: ButtonAppearance get() = this[Appearance.MenuItem]
val Appearances.dialog: PanelAppearance get() = this[Appearance.Dialog]
val Appearances.sheet: PanelAppearance get() = this[Appearance.Sheet]
val Appearances.field: FieldAppearance get() = this[Appearance.Field]
val Appearances.toast: ToastAppearance get() = this[Appearance.Toast]
val Appearances.checkbox: CheckboxAppearance get() = this[Appearance.Checkbox]
val Appearances.progress: ProgressAppearance get() = this[Appearance.Progress]
val Appearances.listRow: ListRowAppearance get() = this[Appearance.ListRow]

val LocalThemeSnapshot = staticCompositionLocalOf<ThemeSnapshot> { BareTheme }
// Empty rather than `Appearances()`, which names fourteen Bare defaults and so keeps them in a web
// build. Lookups are the same: an absent key falls back to its default.
val LocalAppearances = staticCompositionLocalOf { Appearances(emptyMap()) }
val LocalReducedMotion = staticCompositionLocalOf { false }

data class SurfaceEnvironment(
    val textScale: Float = 1f,
    val layoutDirection: LayoutDirection? = null,
    val reducedMotion: Boolean = false,
    val keys: KeyConvention = platformKeyConvention(),
    val theme: String? = null,
)

val LocalSurfaceEnvironment = staticCompositionLocalOf { SurfaceEnvironment() }

@Composable
fun SurfaceEnvironmentProvider(environment: SurfaceEnvironment, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val commands = remember { CommandHost() }
    CompositionLocalProvider(
        LocalSurfaceEnvironment provides environment,
        LocalDensity provides Density(density.density, density.fontScale * environment.textScale),
        LocalLayoutDirection provides (environment.layoutDirection ?: LocalLayoutDirection.current),
        LocalCommandHost provides commands,
    ) { Prefetching { OverlayHost(content) } }
}
val LocalCuePlayer = staticCompositionLocalOf<(FeedbackCue) -> Unit> { {} }

@Composable
fun SurfaceTheme(
    snapshot: ThemeSnapshot,
    appearances: Appearances,
    reducedMotion: Boolean = LocalSurfaceEnvironment.current.reducedMotion,
    catalog: AppearanceCatalog? = LocalAppearanceCatalog.current,
    content: @Composable () -> Unit,
) {
    val design = LocalSurfaceDesign.current
    val shown = design?.snapshot(snapshot) ?: snapshot
    val looks = design?.appearances(appearances, catalog) ?: appearances
    CompositionLocalProvider(
        LocalThemeSnapshot provides shown,
        LocalAppearances provides looks,
        LocalAppearanceCatalog provides catalog,
        LocalReducedMotion provides reducedMotion,
        LocalTextSelectionColors provides (looks[Appearance.Text].selection(shown) ?: LocalTextSelectionColors.current),
        content = content,
    )
}
