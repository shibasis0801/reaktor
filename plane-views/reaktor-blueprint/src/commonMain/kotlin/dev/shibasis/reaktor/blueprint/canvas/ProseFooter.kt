package dev.shibasis.reaktor.blueprint.canvas

import dev.shibasis.reaktor.blueprint.BlueprintCardLook

/**
 * The foot of a prose card, from its bottom edge up: the progress track, clear space, then the last line of text.
 * A card whose agent badge shows the progress has no track, and its text keeps the lower place.
 */
internal object ProseFooter {
    const val TrackHeight = 5f
    const val TrackInset = 8f

    /** Clear space between the track and the text above it. */
    const val Clearance = 10f

    private const val LineHeight = 15f
    private const val PlainBottom = 13f
    private const val TextRoom = 34f
    private const val EmptyRoom = 10f

    fun hasTrack(look: BlueprintCardLook): Boolean = look.progress != null && look.agent == null

    fun trackTop(cardHeight: Float): Float = cardHeight - TrackInset - TrackHeight

    /** Where the last line of text ends. */
    fun textBottom(look: BlueprintCardLook, cardHeight: Float): Float =
        if (hasTrack(look)) trackTop(cardHeight) - Clearance else cardHeight - PlainBottom

    /** Where the text starts. Its lines after the first take [wrapHeight]. */
    fun textTop(look: BlueprintCardLook, cardHeight: Float, wrapHeight: Float): Float =
        textBottom(look, cardHeight) - LineHeight - wrapHeight

    /** Height the foot takes from the title. */
    fun room(look: BlueprintCardLook, wrapHeight: Float): Float = when {
        look.subtitle.isNotEmpty() -> TextRoom + wrapHeight + textBottom(look, 0f).let { -it - PlainBottom }
        hasTrack(look) -> -textBottom(look, 0f)
        else -> EmptyRoom
    }
}
