package dev.shibasis.reaktor.blueprint

enum class StrokePattern {
    Solid,
    Dashed,
    Dotted,
    Double,
    ;

    fun dashPattern(): Pair<Float, Float>? = when (this) {
        Solid -> null
        Dashed -> 6f to 3f
        Dotted -> 2f to 4f
        Double -> 8f to 2f
    }
}

enum class BandPattern {
    None,
    Diagonal,
    CrossHatch,
}

enum class EndpointShape {
    Circle,
    HollowCircle,
    Diamond,
    Square,
    OpenArc,
}

/**
 * Product-agnostic redundant visual encoding for graph edges, overlays, and marks.
 * Combines stroke pattern, optional underlay band pattern, endpoint geometry, screen-space stroke
 * widths, and an accessible description so color is never the sole carrier of meaning.
 */
data class BlueprintVisualEncoding(
    val stroke: StrokePattern = StrokePattern.Solid,
    val band: BandPattern = BandPattern.None,
    val endpoint: EndpointShape? = null,
    val screenWidthDp: Float = 2f,
    val bandWidthDp: Float = 0f,
    val bandAlpha: Float = 0.24f,
    val accessibleLabel: String? = null,
) {
    init {
        require(screenWidthDp.isFinite() && screenWidthDp > 0f) {
            "screenWidthDp must be positive and finite, got $screenWidthDp"
        }
        require(bandWidthDp.isFinite() && bandWidthDp >= 0f) {
            "bandWidthDp must be non-negative and finite, got $bandWidthDp"
        }
        require(bandAlpha.isFinite() && bandAlpha in 0f..1f) {
            "bandAlpha must be in [0, 1], got $bandAlpha"
        }
    }

    fun effectiveDash(): Pair<Float, Float>? = stroke.dashPattern()

    companion object {
        const val MEANING_BEARING_MIN_ALPHA = 0.92f
    }
}
