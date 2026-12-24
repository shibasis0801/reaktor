package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import kotlin.math.max
import kotlin.math.min

/** Contrast of two opaque colours as WCAG 2.2 measures it: 1 for equal ones, 21 for black on white. */
fun contrastRatio(ink: Color, ground: Color): Float {
    val one = ink.luminance() + Flare
    val other = ground.luminance() + Flare
    return max(one, other) / min(one, other)
}

/** The least contrast that text on a graph keeps against what lies behind it, in every theme. */
object BlueprintContrast {
    /** Labels on wires and the chips that name a wire's far end. They are small and lie over other marks. */
    const val Label = 7f

    /** Titles of cards that are quiet while something else is in focus. */
    const val QuietTitle = 4.5f

    /** High-contrast resting stroke and fill strengths calibrated for deep dark and light grounds. */
    internal const val DarkFrameFillAlpha = 0.80f
    internal const val LightFrameFillAlpha = 0.66f
    internal const val DarkFrameMutedFillAlpha = 0.44f
    internal const val LightFrameMutedFillAlpha = 0.34f
    internal const val DarkFrameOutlineAlpha = 0.54f
    internal const val LightFrameOutlineAlpha = 0.54f
    internal const val DarkRestingCardBorderAlpha = 0.56f
    internal const val LightRestingCardBorderAlpha = 0.34f
    internal const val DarkNestedCardBorderAlpha = 0.44f
    internal const val LightNestedCardBorderAlpha = 0.24f
    internal const val DarkSummaryPlateBorderAlpha = 0.62f
    internal const val LightSummaryPlateBorderAlpha = 0.46f
    internal const val DarkTitledBorderAlpha = 0.62f
    internal const val LightTitledBorderAlpha = 0.48f
}

/** Black or white, whichever stands out more against this colour. */
internal fun Color.contrasting(): Color =
    if (contrastRatio(Color.White, this) >= contrastRatio(Color.Black, this)) Color.White else Color.Black

/** This colour, moved towards black or white only as far as it must go to reach [least] on [ground]. */
internal fun Color.readableOn(ground: Color, least: Float = BlueprintContrast.Label): Color {
    if (contrastRatio(this, ground) >= least) return this
    val pole = ground.contrasting()
    return lerp(this, pole, leastShare { contrastRatio(lerp(this, pole, it), ground) >= least })
}

/** The lowest opacity at which [ink] still reads at [least] on every one of [grounds]. */
internal fun quietOpacity(ink: Color, grounds: List<Color>, least: Float = BlueprintContrast.QuietTitle): Float =
    leastShare { share ->
        grounds.all { contrastRatio(ink.copy(alpha = share).compositeOver(it), it) >= least }
    }

/** The smallest share from 0 to 1 that is [enough]. It is 1 when none is. */
private fun leastShare(enough: (Float) -> Boolean): Float {
    var short = 0f
    var whole = 1f
    repeat(ShareSteps) {
        val middle = (short + whole) / 2
        if (enough(middle)) whole = middle else short = middle
    }
    return whole
}

private const val Flare = 0.05f
private const val ShareSteps = 9
