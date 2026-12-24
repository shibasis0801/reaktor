package dev.shibasis.reaktor.pdf

import kotlinx.serialization.Serializable
import kotlin.math.abs

sealed interface ProvenanceVerification {
    data object Valid : ProvenanceVerification

    data class Invalid(val reason: String) : ProvenanceVerification
}

@Serializable
data class PdfBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

@Serializable
data class ChunkCitation(
    val documentDigest: ProvenanceDigest,
    val chunkDigest: ProvenanceDigest,
    val pageNumber: Int,
    val chunkIndex: Int,
    val bounds: PdfBounds?,
)

@Serializable
data class TableRow(
    val pageNumber: Int,
    val top: Float,
    val bottom: Float,
    val cells: List<String>,
)

fun DocumentChunk.citation(): ChunkCitation {
    val box = if (words.isEmpty()) {
        null
    } else {
        PdfBounds(
            left = words.minOf(PdfWord::left),
            top = words.minOf(PdfWord::top),
            right = words.maxOf(PdfWord::right),
            bottom = words.maxOf(PdfWord::bottom),
        )
    }
    return ChunkCitation(
        documentDigest = documentDigest,
        chunkDigest = digest,
        pageNumber = pageNumber,
        chunkIndex = chunkIndex,
        bounds = box,
    )
}

/**
 * Verifies the complete SHA-256 provenance chain of an [IngestedDocument]: optional source bytes,
 * chunk-level document bindings, contiguous indexing, UTF-8 lengths, chunk digests, and root digest.
 */
object DocumentProvenance {
    fun verify(document: IngestedDocument, rawBytes: ByteArray? = null): ProvenanceVerification {
        val headerFailure = verifyHeader(document, rawBytes)
        if (headerFailure != null) return headerFailure
        val chunkFailure = verifyChunks(document)
        if (chunkFailure != null) return chunkFailure
        val expectedRoot = ProvenanceDigest.forRoot(
            document.documentDigest,
            document.chunks.map(DocumentChunk::digest),
        )
        return if (expectedRoot == document.provenanceRoot) {
            ProvenanceVerification.Valid
        } else {
            ProvenanceVerification.Invalid("Provenance root digest mismatch")
        }
    }

    private fun verifyHeader(
        document: IngestedDocument,
        rawBytes: ByteArray?,
    ): ProvenanceVerification.Invalid? {
        if (document.ingestedPages < 0 || document.ingestedPages > document.totalPages) {
            return ProvenanceVerification.Invalid("ingestedPages exceeds totalPages")
        }
        if (rawBytes != null) {
            if (rawBytes.size != document.sourceBytes) {
                return ProvenanceVerification.Invalid("Source byte length mismatch")
            }
            if (ProvenanceDigest.forDocument(rawBytes) != document.documentDigest) {
                return ProvenanceVerification.Invalid("Source document SHA-256 mismatch")
            }
        }
        return null
    }

    private fun verifyChunks(document: IngestedDocument): ProvenanceVerification.Invalid? {
        for ((index, chunk) in document.chunks.withIndex()) {
            val failure = verifyChunk(document.documentDigest, index, chunk)
            if (failure != null) return failure
        }
        return null
    }

    private fun verifyChunk(
        documentDigest: ProvenanceDigest,
        expectedIndex: Int,
        chunk: DocumentChunk,
    ): ProvenanceVerification.Invalid? {
        if (chunk.documentDigest != documentDigest) {
            return ProvenanceVerification.Invalid("Chunk $expectedIndex documentDigest mismatch")
        }
        if (chunk.chunkIndex != expectedIndex) {
            return ProvenanceVerification.Invalid("Chunk $expectedIndex has non-contiguous index ${chunk.chunkIndex}")
        }
        val expectedDigest = ProvenanceDigest.forChunk(
            documentDigest = documentDigest,
            pageNumber = chunk.pageNumber,
            chunkIndex = chunk.chunkIndex,
            pageChunkIndex = chunk.pageChunkIndex,
            text = chunk.text,
        )
        return if (expectedDigest == chunk.digest) {
            null
        } else {
            ProvenanceVerification.Invalid("Chunk $expectedIndex provenance digest mismatch")
        }
    }
}

/**
 * Reconstructs tabular rows and column cells from positioned [PdfWord] boxes using consistent
 * reading-order clustering across JVM, iOS, and Android PdfBox readers.
 */
object PositionedRows {
    fun extract(page: PdfPage, columnGapFactor: Float = 1.2f): List<TableRow> {
        require(columnGapFactor > 0f && columnGapFactor.isFinite()) { "columnGapFactor must be finite and positive" }
        if (page.words.isEmpty()) return emptyList()
        val clusters = clusterRows(page.words)
        return clusters
            .sortedBy { row -> row.minOf(PdfWord::top) }
            .map { rowWords -> toTableRow(page.number, rowWords, columnGapFactor) }
    }

    private fun clusterRows(words: List<PdfWord>): List<MutableList<PdfWord>> {
        val sorted = words.sortedWith(compareBy<PdfWord> { it.bottom }.thenBy { it.left })
        val rows = mutableListOf<MutableList<PdfWord>>()
        for (word in sorted) {
            val target = rows.lastOrNull { existing -> sameRow(existing.first(), word) }
            if (target != null) {
                target += word
            } else {
                rows += mutableListOf(word)
            }
        }
        return rows
    }

    private fun sameRow(anchor: PdfWord, candidate: PdfWord): Boolean {
        val height = maxOf(anchor.bottom - anchor.top, candidate.bottom - candidate.top, 1f)
        return abs(candidate.bottom - anchor.bottom) <= height * 0.5f
    }

    private fun toTableRow(
        pageNumber: Int,
        rowWords: List<PdfWord>,
        columnGapFactor: Float,
    ): TableRow {
        val ordered = rowWords.sortedBy(PdfWord::left)
        val cells = mutableListOf<String>()
        val current = StringBuilder()
        var previous: PdfWord? = null
        for (word in ordered) {
            val prev = previous
            if (prev != null) {
                val height = maxOf(prev.bottom - prev.top, word.bottom - word.top, 1f)
                val gap = word.left - prev.right
                if (gap > height * columnGapFactor) {
                    cells += current.toString()
                    current.clear()
                } else {
                    current.append(' ')
                }
            }
            current.append(word.text)
            previous = word
        }
        if (current.isNotEmpty()) cells += current.toString()
        return TableRow(
            pageNumber = pageNumber,
            top = ordered.minOf(PdfWord::top),
            bottom = ordered.maxOf(PdfWord::bottom),
            cells = cells,
        )
    }
}
