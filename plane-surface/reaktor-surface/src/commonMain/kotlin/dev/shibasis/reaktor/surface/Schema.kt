package dev.shibasis.reaktor.surface

import kotlin.math.roundToInt

data class Rgba(val argb: Long) {
    val alpha: Int get() = ((argb ushr 24) and 0xFFL).toInt()
    val red: Int get() = ((argb ushr 16) and 0xFFL).toInt()
    val green: Int get() = ((argb ushr 8) and 0xFFL).toInt()
    val blue: Int get() = (argb and 0xFFL).toInt()

    fun withAlpha(fraction: Float): Rgba {
        val a = (fraction.coerceIn(0f, 1f) * 255f).roundToInt().toLong()
        return Rgba((a shl 24) or (argb and 0x00FFFFFFL))
    }

    fun compositeOver(background: Rgba): Rgba {
        if (alpha >= 255) return this
        if (alpha <= 0) return background
        val sa = alpha / 255f
        val inv = 1f - sa
        val r = (red * sa + background.red * inv).roundToInt().coerceIn(0, 255)
        val g = (green * sa + background.green * inv).roundToInt().coerceIn(0, 255)
        val b = (blue * sa + background.blue * inv).roundToInt().coerceIn(0, 255)
        return of(r, g, b, 255)
    }

    fun cssHex(): String = "#" + (argb and 0x00FFFFFFL).toString(16).padStart(6, '0')

    fun css(): String = if (alpha >= 255) {
        cssHex()
    } else {
        val a = ((alpha / 255.0) * 1000.0).roundToInt() / 1000.0
        "rgba($red,$green,$blue,$a)"
    }

    companion object {
        val Transparent = Rgba(0x00000000L)
        val Black = Rgba(0xFF000000L)
        val White = Rgba(0xFFFFFFFFL)

        fun of(red: Int, green: Int, blue: Int, alpha: Int = 255): Rgba = Rgba(
            ((alpha.toLong() and 0xFFL) shl 24) or
                ((red.toLong() and 0xFFL) shl 16) or
                ((green.toLong() and 0xFFL) shl 8) or
                (blue.toLong() and 0xFFL),
        )
    }
}

interface FillRole

enum class Fill : FillRole {
    Canvas,
    Surface,
    Raised,
    Sunken,
    Overlay,
    Hover,
    Selected,
    Accent,
    AccentSoft,
    OkSoft,
    WarnSoft,
    DangerSoft,
    Scrim,
}

interface LineRole

enum class Line : LineRole {
    Subtle,
    Regular,
    Strong,
    Focus,
    Accent,
    Danger,
}

data class Density(
    val name: String,
    val control: Float,
    val hit: Float,
    val row: Float,
    val gap: Float,
    val padX: Float,
    val bodySp: Float,
    val focusRing: Float = 2f,
) {
    companion object {
        val Touch = Density(
            name = "touch",
            control = 48f,
            hit = 48f,
            row = 56f,
            gap = 12f,
            padX = 16f,
            bodySp = 15f,
        )
        val Comfortable = Density(
            name = "comfortable",
            control = 36f,
            hit = 40f,
            row = 34f,
            gap = 8f,
            padX = 12f,
            bodySp = 13f,
        )
        val Compact = Density(
            name = "compact",
            control = 28f,
            hit = 40f,
            row = 27f,
            gap = 6f,
            padX = 8f,
            bodySp = 12.5f,
        )
    }
}

data class TypeSpec(
    val sizeSp: Float,
    val lineSp: Float,
    val trackingEm: Float = 0f,
    val weight: TypeWeight = TypeWeight.Regular,
)

data class TypeRamp(
    val display: TypeSpec = TypeSpec(26f, 32f, -0.025f, TypeWeight.Bold),
    val title: TypeSpec = TypeSpec(19f, 24f, -0.02f, TypeWeight.Strong),
    val title2: TypeSpec = TypeSpec(16f, 22f, -0.015f, TypeWeight.Strong),
    val title3: TypeSpec = TypeSpec(14f, 20f, -0.01f, TypeWeight.Strong),
    val title4: TypeSpec = TypeSpec(13.5f, 19f, -0.005f, TypeWeight.Strong),
    val body: TypeSpec = TypeSpec(13f, 20f),
    val label: TypeSpec = TypeSpec(12.5f, 16f, weight = TypeWeight.Medium),
    val body2: TypeSpec = TypeSpec(12f, 18f),
    val meta: TypeSpec = TypeSpec(11.5f, 16f),
    val data: TypeSpec = TypeSpec(12f, 18f),
    val caption: TypeSpec = TypeSpec(11f, 15f),
    val micro: TypeSpec = TypeSpec(10f, 14f),
    val eyebrow: TypeSpec = TypeSpec(10.5f, 14f, 0.07f, TypeWeight.Strong),
) {
    fun spec(scale: TypeScale): TypeSpec = when (scale) {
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

    companion object {
        val Default = TypeRamp()
        val Touch = TypeRamp(
            display = TypeSpec(28f, 34f, -0.025f, TypeWeight.Bold),
            title = TypeSpec(22f, 28f, -0.02f, TypeWeight.Strong),
            title2 = TypeSpec(18f, 24f, -0.015f, TypeWeight.Strong),
            title3 = TypeSpec(16f, 22f, -0.01f, TypeWeight.Strong),
            title4 = TypeSpec(15f, 20f, -0.005f, TypeWeight.Strong),
            body = TypeSpec(15f, 22f),
            label = TypeSpec(15f, 20f, weight = TypeWeight.Strong),
            body2 = TypeSpec(13f, 18f),
            meta = TypeSpec(12f, 16f),
            data = TypeSpec(13f, 19f),
            caption = TypeSpec(12f, 16f),
            micro = TypeSpec(11f, 14f),
            eyebrow = TypeSpec(11f, 15f, 0.07f, TypeWeight.Strong),
        )
    }
}

data class Shapes(
    val tight: Float = 6f,
    val control: Float = 10f,
    val card: Float = 14f,
    val panel: Float = 16f,
    val pill: Float = 999f,
) {
    companion object {
        val Default = Shapes()
        val Sharp = Shapes(tight = 5f, control = 8f, card = 12f, panel = 12f)
        val Touch = Shapes(tight = 8f, control = 12f, card = 16f, panel = 20f)
    }
}

data class Breakpoints(
    val medium: Float = 600f,
    val expanded: Float = 840f,
) {
    companion object {
        val Default = Breakpoints()
        val Desktop = Breakpoints(medium = 720f, expanded = 1120f)
    }
}

data class InkPalette(
    val strong: Rgba,
    val text: Rgba,
    val muted: Rgba,
    val unknown: Rgba,
    val accent: Rgba,
    val source: Rgba,
    val busy: Rgba,
    val ok: Rgba,
    val warn: Rgba,
    val danger: Rgba,
    val inverse: Rgba,
    val onAccent: Rgba,
) {
    fun resolve(role: InkRole): Rgba = when (role) {
        Ink.Strong -> strong
        Ink.Text -> text
        Ink.Muted -> muted
        Ink.Unknown -> unknown
        Ink.Accent -> accent
        Ink.Source -> source
        Ink.Busy -> busy
        Ink.Ok -> ok
        Ink.Warn -> warn
        Ink.Danger -> danger
        Ink.Inverse -> inverse
        Ink.OnAccent -> onAccent
        else -> text
    }

    companion object {
        val Dark = InkPalette(
            strong = Rgba(0xFFF3F5F9L),
            text = Rgba(0xFFD5DAE4L),
            muted = Rgba(0xFF8F99ADL),
            unknown = Rgba(0xFF747F95L),
            accent = Rgba(0xFF5C80FFL),
            source = Rgba(0xFF6B8BFFL),
            busy = Rgba(0xFF5C80FFL),
            ok = Rgba(0xFF35C978L),
            warn = Rgba(0xFFF3B84BL),
            danger = Rgba(0xFFFF666BL),
            inverse = Rgba(0xFF0E1014L),
            onAccent = Rgba(0xFFFFFFFFL),
        )
        val Light = InkPalette(
            strong = Rgba(0xFF0D1321L),
            text = Rgba(0xFF232B3AL),
            muted = Rgba(0xFF535E73L),
            unknown = Rgba(0xFF647087L),
            accent = Rgba(0xFF2B56F5L),
            source = Rgba(0xFF2B56F5L),
            busy = Rgba(0xFF2B56F5L),
            ok = Rgba(0xFF0A7C4AL),
            warn = Rgba(0xFF8E5700L),
            danger = Rgba(0xFFC42333L),
            inverse = Rgba(0xFFF3F5F8L),
            onAccent = Rgba(0xFFFFFFFFL),
        )
    }
}

data class FillPalette(
    val canvas: Rgba,
    val surface: Rgba,
    val raised: Rgba,
    val sunken: Rgba,
    val overlay: Rgba,
    val hover: Rgba,
    val selected: Rgba,
    val accent: Rgba,
    val accentSoft: Rgba,
    val okSoft: Rgba,
    val warnSoft: Rgba,
    val dangerSoft: Rgba,
    val scrim: Rgba,
) {
    fun resolve(role: FillRole): Rgba = when (role) {
        Fill.Canvas -> canvas
        Fill.Surface -> surface
        Fill.Raised -> raised
        Fill.Sunken -> sunken
        Fill.Overlay -> overlay
        Fill.Hover -> hover
        Fill.Selected -> selected
        Fill.Accent -> accent
        Fill.AccentSoft -> accentSoft
        Fill.OkSoft -> okSoft
        Fill.WarnSoft -> warnSoft
        Fill.DangerSoft -> dangerSoft
        Fill.Scrim -> scrim
        else -> surface
    }

    companion object {
        val Dark = FillPalette(
            canvas = Rgba(0xFF0E1014L),
            surface = Rgba(0xFF14171DL),
            raised = Rgba(0xFF202530L),
            sunken = Rgba(0xFF101217L),
            overlay = Rgba(0xFF191D25L),
            hover = Rgba(0xFF282E3CL),
            selected = Rgba(0x244C72FFL),
            accent = Rgba(0xFF4C72FFL),
            accentSoft = Rgba(0x244C72FFL),
            okSoft = Rgba(0x2435C978L),
            warnSoft = Rgba(0x24F3B84BL),
            dangerSoft = Rgba(0x24FF666BL),
            scrim = Rgba(0xB8000000L),
        )
        val Light = FillPalette(
            canvas = Rgba(0xFFF3F5F8L),
            surface = Rgba(0xFFFAFBFDL),
            raised = Rgba(0xFFFFFFFFL),
            sunken = Rgba(0xFFECEFF4L),
            overlay = Rgba(0xFFFFFFFFL),
            hover = Rgba(0xFFEDF1F7L),
            selected = Rgba(0x162B56F5L),
            accent = Rgba(0xFF2B56F5L),
            accentSoft = Rgba(0x162B56F5L),
            okSoft = Rgba(0x1A0A7C4AL),
            warnSoft = Rgba(0x1A8E5700L),
            dangerSoft = Rgba(0x1AC42333L),
            scrim = Rgba(0x8A0D1321L),
        )
    }
}

data class LinePalette(
    val subtle: Rgba,
    val regular: Rgba,
    val strong: Rgba,
    val focus: Rgba,
    val accent: Rgba,
    val danger: Rgba,
) {
    fun resolve(role: LineRole): Rgba = when (role) {
        Line.Subtle -> subtle
        Line.Regular -> regular
        Line.Strong -> strong
        Line.Focus -> focus
        Line.Accent -> accent
        Line.Danger -> danger
        else -> regular
    }

    companion object {
        val Dark = LinePalette(
            subtle = Rgba(0xFF1F2430L),
            regular = Rgba(0xFF2C3344L),
            strong = Rgba(0xFF3F485EL),
            focus = Rgba(0xFF4C72FFL),
            accent = Rgba(0x804C72FFL),
            danger = Rgba(0x80FF666BL),
        )
        val Light = LinePalette(
            subtle = Rgba(0xFFE5E9F0L),
            regular = Rgba(0xFFD0D7E2L),
            strong = Rgba(0xFF9AA5B8L),
            focus = Rgba(0xFF2B56F5L),
            accent = Rgba(0x662B56F5L),
            danger = Rgba(0x66C42333L),
        )
    }
}

data class SurfaceSchema(
    val dark: Boolean = true,
    val density: Density = Density.Comfortable,
    val type: TypeRamp = TypeRamp.Default,
    val shapes: Shapes = Shapes.Default,
    val breakpoints: Breakpoints = Breakpoints.Default,
    val inks: InkPalette = InkPalette.Dark,
    val fills: FillPalette = FillPalette.Dark,
    val lines: LinePalette = LinePalette.Dark,
    val fontFamily: String = "system-ui,-apple-system,'Segoe UI',sans-serif",
    val monoFamily: String = "ui-monospace,'SF Mono',Menlo,monospace",
) {
    fun ink(role: InkRole): Rgba = inks.resolve(role)
    fun fill(role: FillRole): Rgba = fills.resolve(role)
    fun line(role: LineRole): Rgba = lines.resolve(role)

    fun toCssVariables(prefix: String = "--surface"): Map<String, String> {
        fun Rgba.opaque() = compositeOver(fills.canvas).cssHex()
        return linkedMapOf(
            "$prefix-scheme" to if (dark) "dark" else "light",
            "$prefix-density" to density.name,
            "$prefix-background" to fills.canvas.opaque(),
            "$prefix-surface" to fills.surface.opaque(),
            "$prefix-raised" to fills.raised.opaque(),
            "$prefix-sunken" to fills.sunken.opaque(),
            "$prefix-overlay" to fills.overlay.opaque(),
            "$prefix-hover" to fills.hover.opaque(),
            "$prefix-selected" to fills.selected.css(),
            "$prefix-accent" to fills.accent.opaque(),
            "$prefix-accent-soft" to fills.accentSoft.css(),
            "$prefix-ok-soft" to fills.okSoft.css(),
            "$prefix-warn-soft" to fills.warnSoft.css(),
            "$prefix-danger-soft" to fills.dangerSoft.css(),
            "$prefix-text-strong" to inks.strong.opaque(),
            "$prefix-text" to inks.text.opaque(),
            "$prefix-muted" to inks.muted.opaque(),
            "$prefix-ok" to inks.ok.opaque(),
            "$prefix-warn" to inks.warn.opaque(),
            "$prefix-danger" to inks.danger.opaque(),
            "$prefix-on-accent" to inks.onAccent.opaque(),
            "$prefix-line-subtle" to lines.subtle.opaque(),
            "$prefix-line" to lines.regular.opaque(),
            "$prefix-line-strong" to lines.strong.opaque(),
            "$prefix-focus" to lines.focus.opaque(),
            "$prefix-font" to fontFamily,
            "$prefix-mono" to monoFamily,
            "$prefix-font-size" to "${type.body.sizeSp}px",
            "$prefix-label-size" to "${type.label.sizeSp}px",
            "$prefix-caption-size" to "${type.caption.sizeSp}px",
            "$prefix-space" to "${density.padX}px",
            "$prefix-gap" to "${density.gap}px",
            "$prefix-control-height" to "${density.control}px",
            "$prefix-hit-size" to "${density.hit}px",
            "$prefix-row-height" to "${density.row}px",
            "$prefix-focus-width" to "${density.focusRing}px",
            "$prefix-radius-tight" to "${shapes.tight}px",
            "$prefix-radius-control" to "${shapes.control}px",
            "$prefix-radius-card" to "${shapes.card}px",
            "$prefix-radius-panel" to "${shapes.panel}px",
        )
    }

    companion object {
        val Dark = SurfaceSchema()
        val Light = SurfaceSchema(
            dark = false,
            inks = InkPalette.Light,
            fills = FillPalette.Light,
            lines = LinePalette.Light,
        )
        val Default = Dark
    }
}
