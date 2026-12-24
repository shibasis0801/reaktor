package dev.shibasis.reaktor.pdf

import kotlin.math.abs

/**
 * One glyph and the box around it, as a platform's PDF library reports it, in points from the
 * page's top-left corner. What a reader hands [PdfWords.of].
 */
class PdfGlyph(val text: String, val left: Float, val top: Float, val right: Float, val bottom: Float)

/**
 * Glyphs into words, by one rule for every reader whose library reports glyphs (PDFBox, on the JVM
 * and on Android), so a table reads the same wherever it is read.
 *
 * A word ends at a space, at a gap wider than a fifth of the text's height, and where the text moves
 * to another line or back along this one. Libraries mark spaces differently (some draw a space
 * glyph, some only leave a gap), and a column in a table is nearly always only a gap.
 */
object PdfWords {
    /** [glyphs] in the order the reader gives them, which within a line should be left to right. */
    fun of(glyphs: List<PdfGlyph>): List<PdfWord> {
        val words = mutableListOf<PdfWord>()
        val run = mutableListOf<PdfGlyph>()
        fun close() {
            if (run.isEmpty()) return
            words += PdfWord(
                run.joinToString("") { it.text },
                run.minOf { it.left }, run.minOf { it.top }, run.maxOf { it.right }, run.maxOf { it.bottom },
            )
            run.clear()
        }
        for (glyph in glyphs) {
            if (glyph.text.isBlank()) {
                close()
                continue
            }
            val last = run.lastOrNull()
            if (last != null && apart(last, glyph)) close()
            run += glyph
        }
        close()
        return words
    }

    private fun apart(before: PdfGlyph, after: PdfGlyph): Boolean {
        val size = maxOf(before.bottom - before.top, after.bottom - after.top, 1f)
        val gap = after.left - before.right
        return gap > size * 0.2f || gap < -size * 0.5f || abs(after.bottom - before.bottom) > size * 0.5f
    }
}
