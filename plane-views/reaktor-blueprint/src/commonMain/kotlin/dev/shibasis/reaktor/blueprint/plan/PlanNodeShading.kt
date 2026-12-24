package dev.shibasis.reaktor.blueprint.plan

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalColors

object PlanNodeShading {
    fun forAttention(urgent: Boolean, colors: MachineSignalColors): PlanNodeShade {
        val dark = colors.canvas.luminance() < 0.5f
        val tone = if (urgent) colors.error else colors.warn
        val fillWeight = when {
            urgent && dark -> 0.38f
            urgent -> 0.24f
            dark -> 0.34f
            else -> 0.22f
        }
        return PlanNodeShade(
            fill = lerp(colors.card, tone, fillWeight),
            rail = tone,
            outline = tone,
            glow = tone,
            badgeTone = if (urgent) PlanBadgeTone.Danger else PlanBadgeTone.Warn,
        )
    }

    fun forItem(
        item: PlanSceneItem,
        interactive: Boolean = false,
        colors: MachineSignalColors = MachineSignalColors.Board,
    ): PlanNodeShade {
        if (item.needsAttention) return forAttention(item.urgentAttention, colors)
        val dark = colors.canvas.luminance() < 0.5f
        return when {
            item.kind == PlanNodeKind.Decision ->
                shade(colors.card, colors.warn, if (dark) 0.34f else 0.22f, colors.warn, colors.warn, PlanBadgeTone.Warn)
            item.blocked ->
                shade(
                    colors.card,
                    colors.error,
                    if (dark) 0.36f else 0.24f,
                    colors.error,
                    colors.error,
                    PlanBadgeTone.Danger,
                )
            item.status == PlanNodeStatus.Doing || item.status == PlanNodeStatus.Check ->
                shade(
                    colors.card,
                    colors.accent,
                    if (dark) 0.34f else 0.22f,
                    colors.accent,
                    colors.accent,
                    PlanBadgeTone.Accent,
                )
            item.status == PlanNodeStatus.Done ->
                shade(
                    colors.card,
                    colors.ok,
                    if (dark) 0.28f else 0.19f,
                    lerp(colors.lineSubtle, colors.ok, if (interactive) 0.92f else 0.78f),
                    null,
                    PlanBadgeTone.Ok,
                )
            item.status == PlanNodeStatus.Dropped -> PlanNodeShade(
                fill = lerp(colors.card, colors.canvas, 0.45f),
                rail = colors.line,
                outline = if (interactive) colors.lineStrong else colors.lineSubtle,
                glow = null,
                badgeTone = PlanBadgeTone.Muted,
            )
            else -> todoShade(item.priority, interactive, dark, colors)
        }
    }

    private fun todoShade(
        priority: PlanNodePriority?,
        interactive: Boolean,
        dark: Boolean,
        colors: MachineSignalColors,
    ): PlanNodeShade {
        val rail = when (priority) {
            PlanNodePriority.Urgent -> colors.error
            PlanNodePriority.High -> colors.warn
            else -> lerp(colors.lineStrong, colors.accent, 0.35f)
        }
        val fill = when (priority) {
            PlanNodePriority.Urgent -> lerp(colors.raised, colors.error, if (dark) 0.22f else 0.14f)
            PlanNodePriority.High -> lerp(colors.raised, colors.warn, if (dark) 0.20f else 0.12f)
            else -> lerp(colors.raised, colors.accent, if (dark) 0.10f else 0.06f)
        }
        val outline = when {
            interactive -> colors.accent
            priority == PlanNodePriority.Urgent -> lerp(colors.line, colors.error, 0.78f)
            priority == PlanNodePriority.High -> lerp(colors.line, colors.warn, 0.68f)
            else -> colors.lineStrong
        }
        return PlanNodeShade(fill = fill, rail = rail, outline = outline, glow = null, badgeTone = PlanBadgeTone.Default)
    }

    private fun shade(
        base: Color,
        tone: Color,
        weight: Float,
        outline: Color,
        glow: Color?,
        badgeTone: PlanBadgeTone,
    ): PlanNodeShade = PlanNodeShade(
        fill = lerp(base, tone, weight),
        rail = tone,
        outline = outline,
        glow = glow,
        badgeTone = badgeTone,
    )
}
