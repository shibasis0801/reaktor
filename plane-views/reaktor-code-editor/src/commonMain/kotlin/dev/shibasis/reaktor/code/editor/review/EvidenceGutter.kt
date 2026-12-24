package dev.shibasis.reaktor.code.editor.review

import dev.shibasis.reaktor.code.CodeSpan

/** Per-line admitted evidence for a source snapshot. Overlapping hunks display the weakest verdict. */
class EvidenceGutter private constructor(private val marks: List<HunkVerdict?>) {
    operator fun get(line: Int): HunkVerdict? = marks.getOrNull(line)

    fun visible(firstLine: Int, lineCount: Int): List<HunkVerdict?> {
        val start = firstLine.coerceIn(0, marks.size)
        val count = lineCount.coerceIn(0, marks.size - start)
        return marks.subList(start, start + count)
    }

    companion object {
        internal fun layout(lineCount: Int, hunks: List<PlanHunk>, verdicts: List<HunkVerdict>): EvidenceGutter {
            require(hunks.size == verdicts.size) { "Every hunk needs its admitted verdict" }
            val boundaries = HunkVerdict.Ranked.map { IntArray(lineCount + 1) }
            hunks.forEachIndexed { index, hunk ->
                val counts = boundaries[HunkVerdict.Ranked.indexOf(verdicts[index])]
                counts[hunk.span.start.line]++
                counts[hunk.span.lastCoveredLine + 1]--
            }
            val active = IntArray(boundaries.size)
            val marks = List(lineCount) { line ->
                boundaries.forEachIndexed { rank, counts -> active[rank] += counts[line] }
                HunkVerdict.Ranked.getOrNull(active.indexOfFirst { it > 0 })
            }
            return EvidenceGutter(marks)
        }
    }
}

private val CodeSpan.lastCoveredLine: Int
    get() = if (end.column == 0 && end.line > start.line) end.line - 1 else end.line
