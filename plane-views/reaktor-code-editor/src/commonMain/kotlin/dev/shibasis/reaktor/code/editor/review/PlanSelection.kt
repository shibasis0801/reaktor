package dev.shibasis.reaktor.code.editor.review

import dev.shibasis.reaktor.code.editor.CodeDocument

/**
 * The hunks a reviewer keeps of one [PlanReview]. Keeping every hunk acts on the reviewed proposal; keeping fewer is
 * changed content the evidence never described, so only the whole, fully verified proposal stays [semantic].
 */
class PlanSelection internal constructor(val review: PlanReview, val kept: List<Int>) {
    val whole: Boolean get() = kept.size == review.hunks.size
    val hunks: List<PlanHunk> get() = kept.map(review.hunks::get)
    val semantic: Boolean get() = whole && review.semantic
    val reason: String?
        get() = when {
            !whole ->
                "Keeping ${kept.size} of ${review.hunks.size} hunks changes the proposal. Plan it again to verify it."
            !review.semantic -> "Some hunks lack Resolved or Compiled evidence sealed into this proposal."
            else -> null
        }

    /** Keeps or drops the hunk at [index]; the last kept hunk stays kept. */
    fun toggle(index: Int): PlanSelection = when {
        index !in kept -> review.select(kept + index)
        kept.size == 1 -> this
        else -> review.select(kept - index)
    }

    /** The source with the kept replacements applied; overlapping kept hunks have no single result. */
    fun apply(): String {
        val spans = hunks.map(PlanHunk::span)
        require(spans.zipWithNext().all { (previous, next) -> previous.end <= next.start }) {
            "Kept hunks overlap; keep one of them"
        }
        var document = CodeDocument.of(review.source)
        for (hunk in hunks.asReversed()) document = document.replace(hunk.span, hunk.replacement)
        return document.render()
    }
}

/** Selects the hunks at [keep]; all of them by default. A discarded review accepts nothing. */
fun PlanReview.select(keep: Collection<Int> = hunks.indices.toList()): PlanSelection {
    require(phase != ReviewSessionPhase.Discarded) { "A discarded review accepts nothing" }
    val kept = keep.distinct().sorted()
    require(kept.isNotEmpty()) { "Keep at least one hunk" }
    require(kept.all { it in hunks.indices }) { "A selected hunk is not part of this proposal" }
    return PlanSelection(this, kept)
}
