package dev.shibasis.reaktor.ui.machinesignal

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.shibasis.reaktor.core.truth.TruthClass
import dev.shibasis.reaktor.surface.Type as SurfaceType

object MachineSignal {
    object Scale {
        object Space {
            val hair = MachineSignal.Space.s0_25
            val tight = MachineSignal.Space.s0_5
            val compact = MachineSignal.Space.s1
            val regular = MachineSignal.Space.s2
            val roomy = MachineSignal.Space.s3
            val section = MachineSignal.Space.s4
            val page = MachineSignal.Space.s5
            val wide = MachineSignal.Space.s6
        }

        object Text {
            val Meta = SurfaceType.Meta
            val Body = SurfaceType.Body
            val Data = SurfaceType.Data.code
            val Title = SurfaceType.Title3.strong
            val Heading = SurfaceType.Title
            val Display = SurfaceType.Display
        }

        object Radius {
            val control = MachineSignal.Radius.control
            val panel = MachineSignal.Radius.panel
            val pill = RoundedCornerShape(percent = 50)
        }

        object Size {
            val control = Editor.controlHeight
            val tableRow = 28.dp
            val listRow = 32.dp
            val toolbar = Editor.toolbarHeight
            val statusBar = Editor.statusHeight
            val controlIcon = Editor.controlIconSize
            val rowIcon = SearchField.iconSize
            val inspector = Editor.inspectorWidth
            val inspectorMin = Editor.navigatorWidth
            val inspectorMax = Breakpoint.compact
            val navigator = Editor.navigatorWidth
            val dropdownMin = Column.w120
            val dropdownMax = 240.dp
            val search = 240.dp
            val popover = 320.dp
        }
    }

    /** Living Graph editor tokens: Obsidian Dark harmonized elevation, contrast & shell geometry. */
    object Editor {
        val Canvas = Color(0xFF0E1014)
        val Surface = Color(0xFF14171D)
        val SurfaceAlt = Color(0xFF101217)
        val Card = Color(0xFF191D25)
        val Raised = Color(0xFF202530)
        val RaisedAlt = Color(0xFF282E3C)
        val LineSubtle = Color(0xFF1F2430)
        val Line = Color(0xFF2C3344)
        val LineStrong = Color(0xFF3F485E)
        val Text = Color(0xFFF3F5F9)
        val Body = Color(0xFFD5DAE4)
        val Muted = Color(0xFF8F99AD)
        val Accent = Color(0xFF4C72FF)
        val AccentSoft = Color(0x244C72FF)
        val AccentLine = Color(0x804C72FF)
        val Selection = Color(0x3D4C72FF)
        val Source = Color(0xFF6B8BFF)
        val Unknown = Color(0xFF747F95)
        val menuHeight = 28.dp
        val toolbarHeight = 42.dp
        val documentTabHeight = 34.dp
        val toolRailWidth = 70.dp
        val toolItemWidth = 60.dp
        val toolItemHeight = 44.dp
        val toolIconSize = 18.dp
        val toolHitSize = toolItemHeight
        val railDividerWidth = 24.dp
        val railActiveBarWidth = 3.dp
        val railActiveBarHeight = 20.dp
        val railSplitBarHeight = 10.dp
        val railBadgeHeight = 16.dp
        val navigatorWidth = 280.dp
        val inspectorWidth = 360.dp
        val inspectorMinWidth = 320.dp
        val inspectorMaxWidth = 440.dp
        val statusHeight = 24.dp
        val drawerStripHeight = 30.dp
        val drawerHeadingHeight = 32.dp
        val drawerGap = 14.dp
        val controlHeight = 28.dp
        val label = 12.5.sp
        val meta = 11.5.sp
        val brand = 13.sp
        val brandWidth = 46.dp
        val menuGap = 18.dp
        val toolbarGap = 9.dp
        val controlGap = 6.dp
        val controlIconSize = 15.dp
        val controlRadius = 8.dp
        val projectControlWidth = 94.dp
        val branchControlWidth = 65.dp
        val searchControlWidth = 218.dp
        val shortcutWidth = 39.dp
        val shortcutHeight = 22.dp
        val targetControlWidth = 104.dp
        val runControlWidth = 60.dp
        val debugControlWidth = 75.dp
        val developControlWidth = 84.dp
        val sectionHeaderHeight = 32.dp
        val treeRowHeight = 27.dp
        val layerRowHeight = 34.dp
        val sectionPaddingX = 10.dp
        val treeIndent = 12.dp
        val smallIconSize = 14.dp
        val graphContextHeight = 38.dp
        val readStateWidth = 88.dp
        const val fontFamily = "Inter"
        const val lineHeight = 1.3f

        /** The text plane inside the shell: what a line of code is painted with. */
        object Code {
            val CurrentLine = Color(0xFF161A22)
            val Selection = Color(0x3D4C72FF)
            val Match = Color(0x40F5B038)
            val MatchActive = Color(0x80F5B038)
            val Occurrence = Color(0x22ADB4C3)
            val Gutter = Color(0xFF5C6676)
            val GutterActive = Color(0xFFADB4C3)
            val GutterLine = Color(0xFF1F2430)
            val Caret = Color(0xFF4C72FF)
            val BracketMatch = Color(0x554C72FF)

            val Keyword = Color(0xFF9A8CFF)
            val Type = Color(0xFF60DDEB)
            val Function = Color(0xFF8DA7FF)
            val Builtin = Color(0xFF55D3C3)
            val Number = Color(0xFFF5B84B)
            val Text = Color(0xFF42D392)
            val Comment = Color(0xFF6B7484)
            val Doc = Color(0xFF7E8AA0)
            val Annotation = Color(0xFFFB923C)
            val Operator = Color(0xFFADB4C3)
            val Bracket = Color(0xFFC6CEDC)

            val fontSize = 13.sp
            val gutterPaddingX = 10.dp
            val lineNumberGap = 12.dp
            val lineNumberWidth = 44.dp
            val caretWidth = 1.5.dp
            const val lineHeight = 1.6f
        }
    }

    val Bg0 = Color(0xFF06080D)
    val Bg1 = Color(0xFF0B1018)
    val Bg2 = Color(0xFF111925)
    val Bg3 = Color(0xFF182235)
    val Bg4 = Color(0xFF22304A)

    val Line1 = Color(0xFF202A3D)
    val Line2 = Color(0xFF2B3850)
    val Line3 = Color(0xFF3A4A68)

    val Text1 = Color(0xFFF0F3F8)
    val Text2 = Color(0xFFB3BDD0)
    val Text3 = Color(0xFF8995AD)
    val Text4 = Color(0xFF7E8494)

    val Accent = Color(0xFF5C80FF)
    val Accent2 = Color(0xFF8DA7FF)
    val AccentSoft = Color(0x1A5C80FF)
    val AccentLine = Color(0x735C80FF)
    val AccentText = Color(0xFFD7E0FF)

    val SelectedSoft = Color(0x205C80FF)
    val Signal = Color(0xFF60DDEB)

    object Entity {
        val Route = Color(0xFF62A5F3)
        val Screen = Color(0xFF5ED987)
        val Container = Color(0xFFCDCBFF)
        val Service = Color(0xFFFE8F42)
        val Cloud = Color(0xFF53CDF0)
        val Actor = Color(0xFFF86C67)
        val Auth = Color(0xFFFB83AE)
        val Infra = Color(0xFF94999F)
        val Agent = Color(0xFF4ED7C7)
        val Topic = Color(0xFFC5E162)
        val Repo = Color(0xFFF7BF43)
        val Interactor = Color(0xFFAC8BFB)
    }

    object Port {
        val Call = Color(0xFF00C5A4)
        val Data = Color(0xFFB5679A)
        val Event = Color(0xFFF89CFF)
        val Route = Color(0xFF00A0C2)
        val Resource = Color(0xFF789B00)
        val Relation = Color(0xFF677C76)
        val Control = Text2
    }

    object Edge {
        val Exec = Port.Call
        val Navigation = Port.Route
        val Data = Port.Data
        val Attachment = Port.Resource
        val Containment = Port.Relation
        val PortOff = Color(0xFF66748B)
    }

    object Status {
        val Ok = Color(0xFF35C978)
        val Warn = Color(0xFFF3B84B)
        val Error = Color(0xFFFF666B)
    }

    object Space {
        val none = 0.dp
        val s0_25 = 1.dp
        val s0_5 = 2.dp
        val s0_75 = 3.dp
        val s1 = 4.dp
        val s1_25 = 5.dp
        val s1_5 = 6.dp
        val s1_75 = 7.dp
        val s2 = 8.dp
        val s2_25 = 9.dp
        val s2_5 = 10.dp
        val s3 = 12.dp
        val s3_5 = 14.dp
        val s4 = 16.dp
        val s4_5 = 18.dp
        val s5 = 24.dp
        val s6 = 32.dp
    }

    object Stroke {
        val hairline = 1.dp
        val bar = 2.dp
    }

    object Dot {
        val small = 6.dp
        val regular = 7.dp
        val large = 8.dp
    }

    object Column {
        val w22 = 22.dp
        val w34 = 34.dp
        val w36 = 36.dp
        val w50 = 50.dp
        val w56 = 56.dp
        val w60 = 60.dp
        val w64 = 64.dp
        val w70 = 70.dp
        val w72 = 72.dp
        val w76 = 76.dp
        val w78 = 78.dp
        val w80 = 80.dp
        val w82 = 82.dp
        val w84 = 84.dp
        val w86 = 86.dp
        val w88 = 88.dp
        val w90 = 90.dp
        val w92 = 92.dp
        val w96 = 96.dp
        val w98 = 98.dp
        val w100 = 100.dp
        val w104 = 104.dp
        val w108 = 108.dp
        val w110 = 110.dp
        val w112 = 112.dp
        val w116 = 116.dp
        val w120 = 120.dp
        val w128 = 128.dp
        val w130 = 130.dp
        val w132 = 132.dp
        val w150 = 150.dp
        val w180 = 180.dp
        val w190 = 190.dp
    }

    object Shape {
        val Tight = RoundedCornerShape(Radius.tight)
        val Control = RoundedCornerShape(Radius.control)
        val Panel = RoundedCornerShape(Radius.panel)
        val Node = RoundedCornerShape(Radius.node)
    }

    object Metrics {
        val topBarHeight = 44.dp
        val modeToolbarHeight = 38.dp
        val workspaceTabsHeight = 34.dp
        val contextBarHeight = 40.dp
        val statusBarHeight = 22.dp
        val drawerStripHeight = 30.dp
        val drawerHeight = 260.dp
        val railStripWidth = 28.dp
        val leftRailWidth = 224.dp
        val inspectorWidth = 296.dp

        val buttonHeight = 30.dp
        val buttonPaddingX = 16.dp
        val ghostPaddingX = 14.dp
        val buttonGap = 7.dp

        val searchFieldHeight = 30.dp
        val searchFieldWidth = 280.dp
        val searchPaddingX = 10.dp

        val modeTabHeight = 26.dp
        val modeTabPaddingX = 11.dp
        val modeTabGap = 6.dp

        val subTabPaddingX = 12.dp
        val subTabPaddingTop = 6.dp
        val subTabGap = 5.dp
        val subTabUnderlineHeight = 2.dp
        val subTabHeight = 27.dp

        val kvRowHeight = 22.dp
        val treeRowHeight = 26.dp
        val commandRowHeight = 44.dp

        val chipPaddingX = 8.dp
        val chipPaddingY = 3.dp
        val entityChipPaddingX = 9.dp
        val entityChipPaddingY = 4.dp
        val statusPillPaddingX = 10.dp
        val statusPillPaddingY = 4.dp
        val statusPillGap = 6.dp
        val countBadgePaddingX = 7.dp
        val countBadgePaddingY = 2.dp
        val kbdPaddingX = 7.dp
        val kbdPaddingY = 3.dp

        val metricTileWidth = 220.dp
        val metricTilePadding = 16.dp
        val metricTileGap = 8.dp

        val shellPaddingX = 14.dp
        val shellGap = 12.dp
        val statusBarGap = 16.dp
        val contextBarGap = 10.dp
        val railStripGap = 10.dp

        val kbdHeight = 19.dp
        val kindBadgeHeight = 19.dp
        val kindBadgePaddingX = 8.dp
        val kindBadgePaddingY = 3.dp
        val entityChipHeight = 22.dp
        val statusPillHeight = 22.dp
        val statusDotSize = 6.dp
        val branchPillHeight = 26.dp
        val branchPillPaddingX = 10.dp
        val branchPillGap = 7.dp
        val treeRowPaddingX = 8.dp
        val treeRowGap = 8.dp
        val commandRowPaddingX = 10.dp
        val commandRowGap = 10.dp
        val envSegmentedHeight = 28.dp
        val envSegmentedPadding = 3.dp
        val envSegmentedGap = 2.dp
        val avatarSize = 28.dp
        val searchFieldGap = 8.dp
        val searchIconSize = 12.dp

        /** The graph surface: ports, nodes, wires and canvas chrome. */
        object Graph {
            val execPin = 12.dp
            val dataPin = 10.dp
            val offPin = 8.dp
            val pinStroke = 1.5.dp
            val rerouteSize = 10.dp

            val nodeWidth = 230.dp
            val nodeHeadHeight = 28.dp
            val nodeFootHeight = 20.dp
            val nodePortRowHeight = 18.dp
            val nodePaddingX = 10.dp
            val scopeSummaryHeight = 60.dp
            val scopeSummaryBodyHeight = 32.dp

            val wireLabelHeight = 20.dp
            val wireLabelPaddingX = 8.dp
            val wireValuePaddingX = 9.dp
            val wireValueGap = 5.dp
            val wireValueRadius = 10.dp

            val minimapWidth = 212.dp
            val minimapHeight = 134.dp
            val zoomClusterHeight = 30.dp
            val zoomClusterPaddingX = 6.dp
            val zoomClusterGap = 2.dp
            val zoomSegmentHeight = 22.dp
            val legendWidth = 196.dp
            val legendPadding = 10.dp
            val legendGap = 2.dp
            val legendRowHeight = 20.dp
            val canvasStatsGap = 8.dp

            val connectionCardHeight = 46.dp
            val connectionCardPaddingX = 12.dp
            val codeDiffHeadHeight = 28.dp
            val codeDiffLineHeight = 20.dp

            val sparklineWidth = 72.dp
            val sparklineHeight = 22.dp
            val sparklineStroke = 1.6.dp
        }
    }

    object Radius {
        val mark = 2.dp
        val tight = 5.dp
        val control = 8.dp
        val panel = 12.dp
        val node = 10.dp
        val card = panel
        val countBadge = 9.dp
        val pill = 10.dp
        val statusPill = 12.dp
    }

    object Type {
        // Prose ramp: harmonized 10.sp hard floor with crisp optical hierarchy across 1440–3360px.
        val label = 12.5.sp
        val body = 13.sp
        val title = 19.sp
        val display = 26.sp
        val title2 = 16.sp
        val title3 = 14.sp
        val title4 = 13.5.sp
        val body2 = 12.sp
        val meta = 11.5.sp
        val fine = 10.sp

        val micro = 10.sp
        val eyebrow = 10.5.sp
        val caption = body
        val control = body
        val heading = title

        // Data ramp: monospaced values in badges, chips, rows and status bars (10.sp hard floor).
        val data = 12.sp
        val dataMicro = 10.sp
        val dataStrong = 11.5.sp

        val eyebrowTracking = 0.07.em
        val kindTracking = 1.sp
        val base = TextStyle(fontSize = body, lineHeight = 20.sp, letterSpacing = 0.sp)
    }

    object AgentBadge {
        val size = Space.s6
        val iconSize = Space.s5
        val stroke = Stroke.bar
        val radius = Radius.control
        val dash = Space.s1
        val gap = Space.s1_5
        const val cycleMillis = 1600L
        const val sweep = .3f
        const val trackAlpha = .25f
        val darkHeat = listOf(
            Color(0xFF5976C9), Color(0xFF568BC0), Color(0xFF45A9B2), Color(0xFF70BA8A),
            Color(0xFFD2B756), Color(0xFFF5B84B), Color(0xFFF89C68), Color(0xFFFFD3BD),
        )
        val lightHeat = listOf(
            Color(0xFF355BA8), Color(0xFF246D9C), Color(0xFF147E85), Color(0xFF4C7F4C),
            Color(0xFF806B14), Color(0xFF9B641B), Color(0xFFAD4528), Color(0xFF9F213E),
        )
    }

    object Breakpoint {
        val compact = 720.dp
        val extraWide = 1500.dp
        val medium = 900.dp
        val wide = 1240.dp
        val ultrawide = 2200.dp
    }

    /**
     * reaktor.pen's interaction geometry: ms2-control, ms2-hit and ms2-focus. A control read and pressed
     * on its own is [control] tall, nothing the pointer aims at is under [hit] on either side (the compact
     * chrome's 28 dp pill sits inside its target), and keyboard focus draws a [focusRing] ring.
     */
    object Target {
        val control = 36.dp
        val hit = 40.dp
        val focusRing = 2.dp
    }

    /** Reading and container measure tokens: prose, forms/cards, and split-capable ledgers. */
    object Measure {
        val prose = 760.dp
        val form = 960.dp
        val ledger = 1440.dp
        val catalogCardMin = 360.dp
    }

    object Badge {
        val radius = 6.dp
        val minHeight = 18.dp
        val compactHeight = 16.dp
        val dotSize = 6.dp
        const val alertAlpha = 0.14f
        const val alertBorderAlpha = 0.35f
        const val quietAlpha = 0.10f
    }

    object Inspector {
        val defaultWidth = 360.dp
        val minWidth = 320.dp
        val maxWidth = 440.dp
    }

    object Chart {
        val empty = Color.White.copy(alpha = .08f)
        val track = Color.White.copy(alpha = .05f)
        val selection = Color.White
    }

    object ChartLegend {
        val swatchSize = 8.dp
    }

    object ColorPicker {
        val bar = 12.dp
        val check = 4.dp
        val square = 132.dp
        val swatch = 14.dp
        val thumb = 6.dp
    }

    object GraphResults {
        val width = 300.dp
    }

    object Icon {
        val viewport = 24.dp
        val fill = Color.Black
    }

    object Palette {
        val emptyInset = 20.dp
        val maxHeight = 480.dp
        val maxWidth = 620.dp
        val minWidth = 620.dp
        val topInset = 72.dp
    }

    object RowMarker {
        val compactHeight = 12.dp
        val height = 14.dp
        val outlineHeight = 13.dp
        val width = 3.dp
    }

    object Scrim {
        val modal = Color.Black.copy(alpha = .72f)
        val readout = Color.Black.copy(alpha = .62f)
    }

    object SearchField {
        val iconSize = 13.dp
    }

    object Sparkline {
        val deployTrafficWidth = 56.dp
        val errorsHeight = 18.dp
        val inlineHeight = 14.dp
        val portLatencyWidth = 80.dp
        val requestsHeight = 36.dp
        val resourceTrafficWidth = 96.dp
        val usageHeight = 28.dp
    }

    object WindowChrome {
        val trafficLightRowHeight = 40.dp
        val trafficLightsWidth = 78.dp
    }

    fun provenance(truth: TruthClass): ProvenanceColors = when (truth) {
        TruthClass.Live -> ProvenanceColors(Color(0xFF35C978), Color(0x1435C978), Color(0x5235C978))
        TruthClass.Source -> ProvenanceColors(Color(0xFF5C80FF), Color(0x165C80FF), Color(0x525C80FF))
        TruthClass.Inferred -> ProvenanceColors(Color(0xFFB07CFF), Color(0x14B07CFF), Color(0x52B07CFF))
        TruthClass.Imported -> ProvenanceColors(Color(0xFF4DD0E1), Color(0x144DD0E1), Color(0x524DD0E1))
        TruthClass.Stale, TruthClass.Partial ->
            ProvenanceColors(Color(0xFFF3B84B), Color(0x14F3B84B), Color(0x52F3B84B))
        TruthClass.Fixture -> ProvenanceColors(Color(0xFF748198), Color(0x14748198), Color(0x52748198))
        TruthClass.Failed -> ProvenanceColors(Color(0xFFFF666B), Color(0x14FF666B), Color(0x52FF666B))
        TruthClass.Unknown -> ProvenanceColors(Color(0xFF748198), Color(0x0F748198), Color(0x33748198))
    }

    fun statusColor(status: String): Color = when (status.lowercase()) {
        "available", "succeeded", "ok" -> Status.Ok
        "degraded", "partial", "awaitingapproval" -> Status.Warn
        "unavailable", "failed", "blocked" -> Status.Error
        else -> Text4
    }

    fun entityColor(kind: String): Color = when (kind.lowercase()) {
        "route" -> Entity.Route
        "screen", "ui" -> Entity.Screen
        "container", "group" -> Entity.Container
        "service", "worker" -> Entity.Service
        "cloud", "edge" -> Entity.Cloud
        "actor" -> Entity.Actor
        "auth" -> Entity.Auth
        "infra" -> Entity.Infra
        "agent" -> Entity.Agent
        "topic", "queue" -> Entity.Topic
        "repository", "repo", "data", "database", "store" -> Entity.Repo
        "interactor" -> Entity.Interactor
        else -> Text3
    }
}

data class ProvenanceColors(val base: Color, val soft: Color, val line: Color)
