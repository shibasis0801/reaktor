package dev.shibasis.reaktor.ui.machinesignal

import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.shibasis.reaktor.core.truth.TruthClass
import dev.shibasis.reaktor.surface.Breakpoints
import dev.shibasis.reaktor.surface.Density
import dev.shibasis.reaktor.surface.FillPalette
import dev.shibasis.reaktor.surface.Ink
import dev.shibasis.reaktor.surface.InkPalette
import dev.shibasis.reaktor.surface.InkRole
import dev.shibasis.reaktor.surface.LinePalette
import dev.shibasis.reaktor.surface.Shapes
import dev.shibasis.reaktor.surface.SurfaceSchema
import dev.shibasis.reaktor.surface.ThemeMismatch
import dev.shibasis.reaktor.surface.ThemeSnapshot
import dev.shibasis.reaktor.surface.TypeRamp
import dev.shibasis.reaktor.surface.TypeScale
import dev.shibasis.reaktor.surface.TypeSpec
import dev.shibasis.reaktor.surface.TypeWeight
import dev.shibasis.reaktor.surface.compose.BareTheme
import dev.shibasis.reaktor.surface.compose.LocalThemeSnapshot
import dev.shibasis.reaktor.surface.compose.SurfaceTheme
import dev.shibasis.reaktor.surface.compose.prototype.LiveTokenStore
import dev.shibasis.reaktor.surface.compose.toRgba
import dev.shibasis.reaktor.ui.ContrastCheck
import dev.shibasis.reaktor.ui.machinesignal.surface.MachineSignalAppearances
import dev.shibasis.reaktor.ui.machinesignal.surface.matrixTextStyle

enum class MachineSignalVariant { Board, Editor }

enum class MachineSignalDensity { Touch, Comfortable, Compact }

enum class MachineSignalMode(val label: String) { Dark("Dark"), Light("Light"), Matrix("Matrix") }

@Immutable
data class MachineSignalColors(
    val canvas: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val raised: Color,
    val raisedAlt: Color,
    val lineSubtle: Color,
    val line: Color,
    val lineStrong: Color,
    val textStrong: Color,
    val text: Color,
    val textMuted: Color,
    val textFaint: Color,
    val controlAccent: Color,
    val controlAccentSoft: Color,
    val accent: Color = MachineSignal.Accent,
    val accentHover: Color = MachineSignal.Accent2,
    val accentSoft: Color = MachineSignal.AccentSoft,
    val accentLine: Color = MachineSignal.AccentLine,
    val accentText: Color = MachineSignal.AccentText,
    val selection: Color = MachineSignal.Editor.Code.Selection,
    val ok: Color = MachineSignal.Status.Ok,
    val warn: Color = MachineSignal.Status.Warn,
    val error: Color = MachineSignal.Status.Error,
    val menu: Color = MachineSignal.Bg2,
    val onMenu: Color = MachineSignal.Text1,
    val rowHover: Color = MachineSignal.Bg2,
    val rowSelected: Color = MachineSignal.SelectedSoft,
    val source: Color = MachineSignal.Editor.Source,
    val onAccent: Color = Color.White,
    val entities: MachineSignalEntities = MachineSignalEntities(),
    val ready: Color = MachineSignal.Signal,
    val ports: MachineSignalPorts = MachineSignalPorts(control = text),
    val card: Color = surface,
) {
    companion object {
        val Board = MachineSignalColors(
            canvas = MachineSignal.Bg0,
            surface = MachineSignal.Bg1,
            surfaceAlt = MachineSignal.Bg2,
            raised = MachineSignal.Bg3,
            raisedAlt = MachineSignal.Bg4,
            lineSubtle = MachineSignal.Line1,
            line = MachineSignal.Line2,
            lineStrong = MachineSignal.Line3,
            textStrong = MachineSignal.Text1,
            text = MachineSignal.Text2,
            textMuted = MachineSignal.Text3,
            textFaint = MachineSignal.Text4,
            controlAccent = MachineSignal.Accent,
            controlAccentSoft = MachineSignal.AccentSoft,
        )

        val Light = MachineSignalColors(
            canvas = Color(0xFFF3F5F8),
            surface = Color(0xFFFAFBFD),
            surfaceAlt = Color(0xFFECEFF4),
            raised = Color(0xFFFFFFFF),
            raisedAlt = Color(0xFFF1F4F9),
            lineSubtle = Color(0xFFE5E9F0),
            line = Color(0xFFD0D7E2),
            lineStrong = Color(0xFF9AA5B8),
            textStrong = Color(0xFF0D1321),
            text = Color(0xFF232B3A),
            textMuted = Color(0xFF535E73),
            textFaint = Color(0xFF647087),
            controlAccent = Color(0xFF2B56F5),
            controlAccentSoft = Color(0x162B56F5),
            accent = Color(0xFF2B56F5),
            accentHover = Color(0xFF1F45D8),
            accentSoft = Color(0x162B56F5),
            accentLine = Color(0x662B56F5),
            accentText = Color(0xFF2B56F5),
            selection = Color(0x2E2B56F5),
            ok = Color(0xFF0A7C4A),
            warn = Color(0xFF8E5700),
            error = Color(0xFFC42333),
            menu = Color(0xFFFFFFFF),
            onMenu = Color(0xFF0D1321),
            rowHover = Color(0xFFEDF1F7),
            rowSelected = Color(0x142B56F5),
            source = Color(0xFF2B56F5),
            onAccent = Color.White,
            entities = MachineSignalEntities(
                route = Color(0xFF3168B8), screen = Color(0xFF227943), container = Color(0xFF756180),
                service = Color(0xFFAD4B03), cloud = Color(0xFF01728C), actor = Color(0xFFAD3A39),
                auth = Color(0xFFA9416D), infra = Color(0xFF646A70), agent = Color(0xFF006158),
                topic = Color(0xFF5E7005), repo = Color(0xFF876104), interactor = Color(0xFF734FBB),
                exec = Color(0xFF3B9881), navigation = Color(0xFF0092C1), data = Color(0xFF650078),
                attachment = Color(0xFF8B8A00), containment = Color(0xFF596359), portOff = Color(0xFF526078),
            ),
            ready = Color(0xFF00798A),
            ports = MachineSignalPorts(
                call = Color(0xFF3B9881),
                data = Color(0xFF650078),
                event = Color(0xFF9D578F),
                route = Color(0xFF0092C1),
                resource = Color(0xFF8B8A00),
                relation = Color(0xFF596359),
                control = Color(0xFF232B3A),
            ),
            card = Color(0xFFFFFFFF),
        )

        val Matrix = MachineSignalColors(
            canvas = Color(0xFF020604),
            surface = Color(0xFF040D08),
            surfaceAlt = Color(0xFF07140D),
            raised = Color(0xFF0A1E12),
            raisedAlt = Color(0xFF10301C),
            lineSubtle = Color(0xFF0C2314),
            line = Color(0xFF174529),
            lineStrong = Color(0xFF317848),
            textStrong = Color(0xFFE0FFE7),
            text = Color(0xFFBFECCD),
            textMuted = Color(0xFF86B997),
            textFaint = Color(0xFF78AA8A),
            controlAccent = Color(0xFF64FF8F),
            controlAccentSoft = Color(0x1464FF8F),
            accent = Color(0xFF64FF8F),
            accentHover = Color(0xFF9DFFB9),
            accentSoft = Color(0x1464FF8F),
            accentLine = Color(0x6664FF8F),
            accentText = Color(0xFF9DFFB9),
            selection = Color(0x4064FF8F),
            ok = Color(0xFF96BA00),
            warn = Color(0xFFFFD47A),
            error = Color(0xFFFF8C9A),
            menu = Color(0xFF0B1E14),
            onMenu = Color(0xFFE0FFE7),
            rowHover = Color(0xFF10281B),
            rowSelected = Color(0x2064FF8F),
            source = Color(0xFF9DFFE0),
            onAccent = Color(0xFF031208),
            entities = MachineSignalEntities(
                route = Color(0xFF1CFFE0), screen = Color(0xFF009580), container = Color(0xFF00C499),
                service = Color(0xFF768682), cloud = Color(0xFF30D000), actor = Color(0xFFF1FCF0),
                auth = Color(0xFF97E78C), infra = Color(0xFF719000), agent = Color(0xFFC8F500),
                topic = Color(0xFFAAB0A2), repo = Color(0xFF6A8B68), interactor = Color(0xFF77A99E),
                exec = Color(0xFF00B204), navigation = Color(0xFF00AD98), data = Color(0xFFCEFF47),
                attachment = Color(0xFF5C7300), containment = Color(0xFF83877A), portOff = Color(0xFF78AA8A),
            ),
            ready = MachineSignal.Signal,
            ports = MachineSignalPorts(
                call = Color(0xFF00B204),
                data = Color(0xFFCEFF47),
                event = Color(0xFF21715A),
                route = Color(0xFF00AD98),
                resource = Color(0xFF5C7300),
                relation = Color(0xFF83877A),
                control = Color(0xFFBFECCD),
            ),
        )

        val Editor = MachineSignalColors(
            canvas = MachineSignal.Editor.Canvas,
            surface = MachineSignal.Editor.Surface,
            surfaceAlt = MachineSignal.Editor.SurfaceAlt,
            raised = MachineSignal.Editor.Raised,
            raisedAlt = MachineSignal.Editor.RaisedAlt,
            lineSubtle = MachineSignal.Editor.LineSubtle,
            line = MachineSignal.Editor.Line,
            lineStrong = MachineSignal.Editor.LineStrong,
            textStrong = MachineSignal.Editor.Text,
            text = MachineSignal.Editor.Body,
            textMuted = MachineSignal.Editor.Muted,
            textFaint = MachineSignal.Editor.Unknown,
            controlAccent = MachineSignal.Editor.Accent,
            controlAccentSoft = MachineSignal.Editor.AccentSoft,
            accent = MachineSignal.Editor.Accent,
            accentHover = MachineSignal.Editor.Source,
            accentSoft = MachineSignal.Editor.AccentSoft,
            accentLine = MachineSignal.Editor.AccentLine,
            accentText = Color(0xFFD7E2FF),
            selection = MachineSignal.Editor.Selection,
            ok = Color(0xFF2DD488),
            warn = Color(0xFFF5B038),
            error = Color(0xFFFF666B),
            menu = MachineSignal.Editor.Raised,
            onMenu = MachineSignal.Editor.Text,
            rowHover = MachineSignal.Editor.Raised,
            rowSelected = MachineSignal.Editor.AccentSoft,
            onAccent = Color.White,
            ports = MachineSignalPorts(control = MachineSignal.Editor.Body),
            card = MachineSignal.Editor.Card,
        )
    }
}

enum class EntityInk : InkRole { Route, Screen, Container, Service, Cloud, Actor, Auth, Infra, Agent, Topic, Repo, Interactor }

data class ProvenanceInk(val truth: TruthClass) : InkRole

enum class BoardInk : InkRole { Text1, Text2, Text3, Text4, AccentText }

enum class SignalInk : InkRole { Soft, Dim, ScreenReadout, ScreenAction, ScreenNote, Code, Gutter, Rule }

@Immutable
data class MachineSignalPorts(
    val call: Color = MachineSignal.Port.Call,
    val data: Color = MachineSignal.Port.Data,
    val event: Color = MachineSignal.Port.Event,
    val route: Color = MachineSignal.Port.Route,
    val resource: Color = MachineSignal.Port.Resource,
    val control: Color = MachineSignal.Port.Control,
    val relation: Color = MachineSignal.Port.Relation,
)

@Immutable
data class MachineSignalEntities(
    val route: Color = MachineSignal.Entity.Route,
    val screen: Color = MachineSignal.Entity.Screen,
    val container: Color = MachineSignal.Entity.Container,
    val service: Color = MachineSignal.Entity.Service,
    val cloud: Color = MachineSignal.Entity.Cloud,
    val actor: Color = MachineSignal.Entity.Actor,
    val auth: Color = MachineSignal.Entity.Auth,
    val infra: Color = MachineSignal.Entity.Infra,
    val agent: Color = MachineSignal.Entity.Agent,
    val topic: Color = MachineSignal.Entity.Topic,
    val repo: Color = MachineSignal.Entity.Repo,
    val interactor: Color = MachineSignal.Entity.Interactor,
    val exec: Color = MachineSignal.Edge.Exec,
    val navigation: Color = MachineSignal.Edge.Navigation,
    val data: Color = MachineSignal.Edge.Data,
    val attachment: Color = MachineSignal.Edge.Attachment,
    val containment: Color = MachineSignal.Edge.Containment,
    val portOff: Color = MachineSignal.Edge.PortOff,
) {
    operator fun get(ink: EntityInk): Color = when (ink) {
        EntityInk.Route -> route
        EntityInk.Screen -> screen
        EntityInk.Container -> container
        EntityInk.Service -> service
        EntityInk.Cloud -> cloud
        EntityInk.Actor -> actor
        EntityInk.Auth -> auth
        EntityInk.Infra -> infra
        EntityInk.Agent -> agent
        EntityInk.Topic -> topic
        EntityInk.Repo -> repo
        EntityInk.Interactor -> interactor
    }

}

@Immutable
data class MachineSignalType(
    val display: TextUnit = MachineSignal.Type.display,
    val title: TextUnit = MachineSignal.Type.title,
    val title2: TextUnit = MachineSignal.Type.title2,
    val title3: TextUnit = MachineSignal.Type.title3,
    val title4: TextUnit = MachineSignal.Type.title4,
    val body: TextUnit = MachineSignal.Type.body,
    val label: TextUnit = MachineSignal.Editor.label,
    val body2: TextUnit = MachineSignal.Type.body2,
    val meta: TextUnit = MachineSignal.Editor.meta,
    val data: TextUnit = MachineSignal.Type.data,
    val caption: TextUnit = MachineSignal.Type.fine,
    val micro: TextUnit = MachineSignal.Type.dataMicro,
    val eyebrow: TextUnit = MachineSignal.Type.eyebrow,
    val eyebrowTracking: TextUnit = MachineSignal.Type.eyebrowTracking,
    val chromeLine: TextUnit = MachineSignal.Editor.lineHeight.em,
) {
    fun size(scale: TypeScale): TextUnit = when (scale) {
        TypeScale.Display -> display
        TypeScale.Title -> title
        TypeScale.Title2 -> title2
        TypeScale.Title3 -> title3
        TypeScale.Title4 -> title4
        TypeScale.Body -> body
        TypeScale.Label -> label
        TypeScale.Body2 -> body2
        TypeScale.Meta -> meta
        TypeScale.Data -> data
        TypeScale.Caption -> caption
        TypeScale.Micro -> micro
        TypeScale.Eyebrow -> eyebrow
    }

    fun lineHeight(scale: TypeScale): TextUnit = when (scale) {
        TypeScale.Display -> 32.sp
        TypeScale.Title -> 24.sp
        TypeScale.Title2 -> 22.sp
        TypeScale.Title3 -> 20.sp
        TypeScale.Title4 -> 19.sp
        TypeScale.Body -> 20.sp
        TypeScale.Label -> 16.sp
        TypeScale.Body2 -> 18.sp
        TypeScale.Meta -> 16.sp
        TypeScale.Data -> 18.sp
        TypeScale.Caption -> 14.sp
        TypeScale.Micro -> 14.sp
        TypeScale.Eyebrow -> 14.sp
    }

    fun letterSpacing(scale: TypeScale): TextUnit = when (scale) {
        TypeScale.Display -> (-0.025).em
        TypeScale.Title -> (-0.02).em
        TypeScale.Title2 -> (-0.015).em
        TypeScale.Title3 -> (-0.01).em
        TypeScale.Title4 -> (-0.005).em
        TypeScale.Eyebrow -> eyebrowTracking
        TypeScale.Body, TypeScale.Label, TypeScale.Body2, TypeScale.Meta,
        TypeScale.Data, TypeScale.Caption, TypeScale.Micro -> 0.em
    }
}

@Immutable
data class MachineSignalMetrics(
    val controlHeight: Dp,
    val controlPadding: Dp,
    val ghostPadding: Dp,
    val controlGap: Dp,
    val tabHeight: Dp,
    val label: TextUnit,
    val tabLabel: TextUnit,
    val focusRing: Dp,
    val itemRow: Dp,
    val indent: Dp,
    val tableRow: Dp,
) {
    companion object {
        val Touch = MachineSignalMetrics(
            controlHeight = 48.dp,
            controlPadding = 16.dp,
            ghostPadding = 14.dp,
            controlGap = 12.dp,
            tabHeight = 44.dp,
            label = 15.sp,
            tabLabel = 14.sp,
            focusRing = MachineSignal.Target.focusRing,
            itemRow = 56.dp,
            indent = 16.dp,
            tableRow = 48.dp,
        )

        val Comfortable = MachineSignalMetrics(
            controlHeight = MachineSignal.Metrics.buttonHeight,
            controlPadding = MachineSignal.Metrics.buttonPaddingX,
            ghostPadding = MachineSignal.Metrics.ghostPaddingX,
            controlGap = MachineSignal.Metrics.buttonGap,
            tabHeight = MachineSignal.Metrics.subTabHeight,
            label = MachineSignal.Type.control,
            tabLabel = MachineSignal.Type.label,
            focusRing = MachineSignal.Target.focusRing,
            itemRow = MachineSignal.Metrics.treeRowHeight,
            indent = MachineSignal.Space.s3,
            tableRow = MachineSignal.Metrics.kvRowHeight,
        )

        val Compact = MachineSignalMetrics(
            controlHeight = MachineSignal.Editor.controlHeight,
            controlPadding = MachineSignal.Space.s2,
            ghostPadding = MachineSignal.Space.s2,
            controlGap = MachineSignal.Metrics.buttonGap,
            tabHeight = MachineSignal.Editor.documentTabHeight,
            label = MachineSignal.Editor.label,
            tabLabel = MachineSignal.Editor.label,
            focusRing = MachineSignal.Target.focusRing,
            itemRow = MachineSignal.Editor.treeRowHeight,
            indent = MachineSignal.Editor.treeIndent,
            tableRow = MachineSignal.Space.s6,
        )
    }
}

@Immutable
data class MachineSignalSnapshot(
    val variant: MachineSignalVariant,
    val density: MachineSignalDensity,
    val colors: MachineSignalColors,
    val metrics: MachineSignalMetrics,
    val fonts: MachineSignalFonts,
    val type: MachineSignalType = MachineSignalType(),
    val mode: MachineSignalMode = MachineSignalMode.Dark,
) : ThemeSnapshot {
    override val id: String = "machine-signal/${variant.name.lowercase()}/${density.name.lowercase()}" +
        if (mode == MachineSignalMode.Dark) "" else "/${mode.name.lowercase()}"

    override val schema: SurfaceSchema by lazy {
        val dark = mode != MachineSignalMode.Light
        val surfaceDensity = when (density) {
            MachineSignalDensity.Touch -> Density.Touch
            MachineSignalDensity.Comfortable -> Density.Comfortable
            MachineSignalDensity.Compact -> Density.Compact
        }
        val surfaceShapes = if (density == MachineSignalDensity.Touch) Shapes.Touch else Shapes.Sharp
        val surfaceType = if (density == MachineSignalDensity.Touch) {
            TypeRamp.Touch
        } else {
            TypeRamp(
                display = TypeSpec(type.display.value, type.lineHeight(TypeScale.Display).value, -0.025f, TypeWeight.Bold),
                title = TypeSpec(type.title.value, type.lineHeight(TypeScale.Title).value, -0.02f, TypeWeight.Strong),
                title2 = TypeSpec(type.title2.value, type.lineHeight(TypeScale.Title2).value, -0.015f, TypeWeight.Strong),
                title3 = TypeSpec(type.title3.value, type.lineHeight(TypeScale.Title3).value, -0.01f, TypeWeight.Strong),
                title4 = TypeSpec(type.title4.value, type.lineHeight(TypeScale.Title4).value, -0.005f, TypeWeight.Strong),
                body = TypeSpec(type.body.value, type.lineHeight(TypeScale.Body).value),
                label = TypeSpec(type.label.value, type.lineHeight(TypeScale.Label).value, weight = TypeWeight.Medium),
                body2 = TypeSpec(type.body2.value, type.lineHeight(TypeScale.Body2).value),
                meta = TypeSpec(type.meta.value, type.lineHeight(TypeScale.Meta).value),
                data = TypeSpec(type.data.value, type.lineHeight(TypeScale.Data).value),
                caption = TypeSpec(type.caption.value, type.lineHeight(TypeScale.Caption).value),
                micro = TypeSpec(type.micro.value, type.lineHeight(TypeScale.Micro).value),
                eyebrow = TypeSpec(type.eyebrow.value, type.lineHeight(TypeScale.Eyebrow).value, 0.07f, TypeWeight.Strong),
            )
        }
        SurfaceSchema(
            dark = dark,
            density = surfaceDensity,
            type = surfaceType,
            shapes = surfaceShapes,
            breakpoints = if (density == MachineSignalDensity.Touch) Breakpoints.Default else Breakpoints.Desktop,
            inks = InkPalette(
                strong = colors.textStrong.toRgba(),
                text = colors.text.toRgba(),
                muted = colors.textMuted.toRgba(),
                unknown = colors.textFaint.toRgba(),
                accent = colors.controlAccent.toRgba(),
                source = colors.source.toRgba(),
                busy = colors.accent.toRgba(),
                ok = colors.ok.toRgba(),
                warn = colors.warn.toRgba(),
                danger = colors.error.toRgba(),
                inverse = colors.canvas.toRgba(),
                onAccent = colors.onAccent.toRgba(),
            ),
            fills = FillPalette(
                canvas = colors.canvas.toRgba(),
                surface = colors.surface.toRgba(),
                raised = colors.raised.toRgba(),
                sunken = colors.surfaceAlt.toRgba(),
                overlay = colors.menu.toRgba(),
                hover = colors.rowHover.toRgba(),
                selected = colors.rowSelected.toRgba(),
                accent = colors.controlAccent.toRgba(),
                accentSoft = colors.controlAccentSoft.toRgba(),
                okSoft = colors.ok.copy(alpha = 0.14f).toRgba(),
                warnSoft = colors.warn.copy(alpha = 0.14f).toRgba(),
                dangerSoft = colors.error.copy(alpha = 0.14f).toRgba(),
                scrim = MachineSignal.Scrim.modal.toRgba(),
            ),
            lines = LinePalette(
                subtle = colors.lineSubtle.toRgba(),
                regular = colors.line.toRgba(),
                strong = colors.lineStrong.toRgba(),
                focus = colors.controlAccent.toRgba(),
                accent = colors.accentLine.toRgba(),
                danger = colors.error.copy(alpha = 0.45f).toRgba(),
            ),
        )
    }

    fun ink(ink: InkRole): Color = when (ink) {
        Ink.Strong -> colors.textStrong
        Ink.Text -> colors.text
        Ink.Muted -> colors.textMuted
        Ink.Unknown -> colors.textFaint
        Ink.Accent -> colors.controlAccent
        Ink.Source -> colors.source
        Ink.Busy -> colors.accent
        Ink.Ok -> colors.ok
        Ink.Warn -> colors.warn
        Ink.Danger -> colors.error
        Ink.Inverse -> colors.canvas
        Ink.OnAccent -> colors.onAccent
        is EntityInk -> colors.entities[ink]
        is ProvenanceInk -> if (mode == MachineSignalMode.Dark) MachineSignal.provenance(ink.truth).base else when (ink.truth) {
            TruthClass.Live -> colors.ok
            TruthClass.Source -> colors.source
            TruthClass.Inferred -> colors.entities.auth
            TruthClass.Imported -> colors.entities.interactor
            TruthClass.Stale, TruthClass.Partial -> colors.warn
            TruthClass.Failed -> colors.error
            TruthClass.Fixture, TruthClass.Unknown -> colors.textMuted
        }
        BoardInk.Text1 -> colors.textStrong
        BoardInk.Text2 -> colors.text
        BoardInk.Text3 -> colors.textMuted
        BoardInk.Text4 -> colors.textFaint
        BoardInk.AccentText -> colors.accentText
        SignalInk.Soft -> colors.text.copy(alpha = .9f)
        SignalInk.Dim -> colors.textMuted.copy(alpha = .6f)
        SignalInk.ScreenReadout -> colors.onAccent.copy(alpha = .9f)
        SignalInk.ScreenAction -> colors.onAccent.copy(alpha = .8f)
        SignalInk.ScreenNote -> colors.onAccent.copy(alpha = .78f)
        SignalInk.Code -> if (mode == MachineSignalMode.Dark) MachineSignal.Editor.Code.Text else colors.text
        SignalInk.Gutter -> if (mode == MachineSignalMode.Dark) MachineSignal.Editor.Code.Gutter else colors.textFaint
        SignalInk.Rule -> colors.lineStrong
        else -> throw ThemeMismatch("$ink ink", id)
    }

    companion object {
        val Touch = of(MachineSignalVariant.Board, MachineSignalDensity.Touch)
        val Board = of(MachineSignalVariant.Board, MachineSignalDensity.Comfortable)
        val Editor = of(MachineSignalVariant.Editor, MachineSignalDensity.Compact)

        fun of(
            variant: MachineSignalVariant,
            density: MachineSignalDensity,
            fonts: MachineSignalFonts = MachineSignalFonts(),
            mode: MachineSignalMode = MachineSignalMode.Dark,
        ): MachineSignalSnapshot {
            val metrics = when (density) {
                MachineSignalDensity.Touch -> MachineSignalMetrics.Touch
                MachineSignalDensity.Comfortable -> MachineSignalMetrics.Comfortable
                MachineSignalDensity.Compact -> MachineSignalMetrics.Compact
            }
            val colors = when (mode) {
                MachineSignalMode.Dark -> if (variant == MachineSignalVariant.Board) MachineSignalColors.Board else MachineSignalColors.Editor
                MachineSignalMode.Light -> MachineSignalColors.Light
                MachineSignalMode.Matrix -> MachineSignalColors.Matrix
            }
            return MachineSignalSnapshot(variant, density, colors, metrics,
                if (mode == MachineSignalMode.Matrix) fonts.copy(ui = fonts.mono, graphLabel = fonts.mono) else fonts,
                type = if (mode == MachineSignalMode.Matrix) MatrixType else MachineSignalType(), mode = mode)
        }
    }
}

val MachineSignal.colors: MachineSignalColors
    @Composable get() = LocalThemeSnapshot.current.machineSignal.colors

val InkRole.color: Color
    @Composable get() = LocalThemeSnapshot.current.machineSignal.ink(this)

val ThemeSnapshot.machineSignal: MachineSignalSnapshot
    get() = when (this) {
        is MachineSignalSnapshot -> this
        BareTheme -> MachineSignalSnapshot.Board
        else -> throw ThemeMismatch("Machine Signal", id)
    }

internal val ThemeSnapshot.signalOrBoard: MachineSignalSnapshot
    @Composable get() = this as? MachineSignalSnapshot
        ?: MachineSignalSnapshot.of(MachineSignalVariant.Board, MachineSignalDensity.Comfortable, LocalMachineSignalFonts.current)

@Composable
fun MachineSignalSurface(
    variant: MachineSignalVariant,
    density: MachineSignalDensity,
    fonts: MachineSignalFonts = LocalMachineSignalFonts.current,
    mode: MachineSignalMode = (LocalThemeSnapshot.current as? MachineSignalSnapshot)?.mode ?: MachineSignalMode.Dark,
    content: @Composable () -> Unit,
) {
    val themeFonts = if (mode == MachineSignalMode.Matrix) matrixFonts(fonts) else fonts
    val baseSnapshot = remember(variant, density, themeFonts, mode) { MachineSignalSnapshot.of(variant, density, themeFonts, mode) }
    val snapshot = applyLiveTokenOverrides(baseSnapshot)
    val appearances = remember(snapshot) { MachineSignalAppearances(snapshot) }
    val resolvedFonts = snapshot.fonts
    SurfaceTheme(snapshot, appearances, catalog = dev.shibasis.reaktor.ui.machinesignal.surface.MachineSignalCatalog) {
        CompositionLocalProvider(
            LocalMachineSignalFonts provides resolvedFonts,
            LocalContentColor provides snapshot.colors.text,
            LocalTextStyle provides (resolvedFonts.base?.let { LocalTextStyle.current.merge(it) } ?: LocalTextStyle.current).copy(fontFamily = resolvedFonts.ui).let {
                if (mode == MachineSignalMode.Matrix) it.merge(matrixTextStyle(snapshot, snapshot.colors.text))
                else it.copy(fontFeatureSettings = listOfNotNull(it.fontFeatureSettings, "tnum").joinToString(","))
            },
            content = content,
        )
    }
}

private fun applyLiveTokenOverrides(snapshot: MachineSignalSnapshot): MachineSignalSnapshot {
    val themeId = snapshot.id
    val rev = LiveTokenStore.revisionOf(themeId) + LiveTokenStore.revisionOf("*")
    if (rev == 0L && LiveTokenStore.get(themeId, "controlAccent") == null && LiveTokenStore.get(themeId, "canvas") == null) {
        return snapshot
    }
    fun liveColor(name: String, fallback: Color): Color {
        val raw = LiveTokenStore.get(themeId, name) ?: LiveTokenStore.get("machinesignal", name) ?: return fallback
        val hex = raw.trim().removePrefix("#")
        val argb = when (hex.length) {
            6 -> hex.toLongOrNull(16)?.or(0xFF000000L)
            8 -> hex.toLongOrNull(16)
            else -> null
        } ?: return fallback
        return Color(argb.toInt())
    }
    val c = snapshot.colors
    val patched = c.copy(
        canvas = liveColor("canvas", c.canvas),
        surface = liveColor("surface", c.surface),
        surfaceAlt = liveColor("surfaceAlt", c.surfaceAlt),
        card = liveColor("card", c.card),
        raised = liveColor("raised", c.raised),
        lineSubtle = liveColor("lineSubtle", c.lineSubtle),
        line = liveColor("line", c.line),
        lineStrong = liveColor("lineStrong", c.lineStrong),
        textStrong = liveColor("textStrong", c.textStrong),
        text = liveColor("text", c.text),
        textMuted = liveColor("textMuted", c.textMuted),
        textFaint = liveColor("textFaint", c.textFaint),
        controlAccent = liveColor("controlAccent", c.controlAccent),
        accent = liveColor("accent", liveColor("controlAccent", c.accent)),
        accentText = liveColor("accentText", c.accentText),
        ok = liveColor("ok", c.ok),
        warn = liveColor("warn", c.warn),
        error = liveColor("error", c.error),
    )
    return if (patched == c) snapshot else snapshot.copy(colors = patched)
}

/**
 * Audits WCAG 2.2 contrast across core foreground/background pairs in [snapshot].
 * Returns an empty list when every pair meets its target ratio.
 */
fun auditMachineSignalTokenContrast(snapshot: MachineSignalSnapshot): List<String> {
    val c = snapshot.colors
    return ContrastCheck().apply {
        require("${snapshot.id}: textStrong on canvas", c.textStrong, c.canvas, 4.5)
        require("${snapshot.id}: text on canvas", c.text, c.canvas, 4.5)
        require("${snapshot.id}: textStrong on surface", c.textStrong, c.surface, 4.5)
        require("${snapshot.id}: text on surface", c.text, c.surface, 4.5)
        require("${snapshot.id}: textMuted on surface", c.textMuted, c.surface, 4.5)
        require("${snapshot.id}: onMenu on menu", c.onMenu, c.menu, 4.5)
        require("${snapshot.id}: onAccent on controlAccent", c.onAccent, c.controlAccent, 3.0)
        require("${snapshot.id}: ok on surface", c.ok, c.surface, 3.0)
        require("${snapshot.id}: warn on surface", c.warn, c.surface, 3.0)
        require("${snapshot.id}: error on surface", c.error, c.surface, 3.0)
    }.problems
}
