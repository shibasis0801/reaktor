package dev.shibasis.reaktor.pdf

import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.state.StateMachine
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

enum class IngestionPhase {
    Queued,
    Reading,
    Chunking,
    Completed,
    Locked,
    Rejected,
}

object IngestionLifecycle : StateMachine<IngestionPhase>(
    states = IngestionPhase.entries,
    entry = setOf(IngestionPhase.Queued),
    finals = setOf(IngestionPhase.Completed, IngestionPhase.Locked, IngestionPhase.Rejected),
    inFlight = setOf(IngestionPhase.Reading, IngestionPhase.Chunking),
) {
    val beginRead by move(IngestionPhase.Queued, into = IngestionPhase.Reading)
    val rejectBeforeRead by move(IngestionPhase.Queued, into = IngestionPhase.Rejected)
    val beginChunking by move(IngestionPhase.Reading, into = IngestionPhase.Chunking)
    val lock by move(IngestionPhase.Reading, into = IngestionPhase.Locked)
    val rejectRead by move(IngestionPhase.Reading, into = IngestionPhase.Rejected)
    val readTimeout by move(IngestionPhase.Reading, into = IngestionPhase.Rejected, after = 30.seconds)
    val finish by move(IngestionPhase.Chunking, into = IngestionPhase.Completed)
    val rejectChunking by move(IngestionPhase.Chunking, into = IngestionPhase.Rejected)
    val chunkTimeout by move(IngestionPhase.Chunking, into = IngestionPhase.Rejected, after = 30.seconds)
}

@Serializable
data class IngestionLimits(
    val maxInputBytes: Int = DEFAULT_MAX_INPUT_BYTES,
    val maxPages: Int = DEFAULT_MAX_PAGES,
    val maxChunkBytes: Int = DEFAULT_MAX_CHUNK_BYTES,
    val maxTotalChunks: Int = DEFAULT_MAX_TOTAL_CHUNKS,
    val requireWordPositions: Boolean = false,
    val maxTotalTextBytes: Int = DEFAULT_MAX_TOTAL_TEXT_BYTES,
) {
    init {
        require(maxInputBytes >= 1) { "maxInputBytes must be positive" }
        require(maxPages >= 1) { "maxPages must be positive" }
        require(maxChunkBytes >= MIN_CHUNK_BYTES) { "maxChunkBytes must be at least $MIN_CHUNK_BYTES" }
        require(maxTotalChunks >= 1) { "maxTotalChunks must be positive" }
        require(maxTotalTextBytes >= maxChunkBytes) { "maxTotalTextBytes must be at least maxChunkBytes" }
    }

    companion object {
        const val DEFAULT_MAX_INPUT_BYTES: Int = 20 * 1024 * 1024
        const val DEFAULT_MAX_PAGES: Int = 250
        const val DEFAULT_MAX_CHUNK_BYTES: Int = 4_096
        const val DEFAULT_MAX_TOTAL_CHUNKS: Int = 1_000
        const val DEFAULT_MAX_TOTAL_TEXT_BYTES: Int = 512 * 1024
        const val MIN_CHUNK_BYTES: Int = 16
    }
}

@Serializable
data class DocumentChunk(
    val documentDigest: ProvenanceDigest,
    val pageNumber: Int,
    val chunkIndex: Int,
    val pageChunkIndex: Int,
    val text: String,
    val utf8Bytes: Int,
    val words: List<PdfWord> = emptyList(),
    val digest: ProvenanceDigest,
) {
    init {
        require(pageNumber >= 1) { "pageNumber must be >= 1" }
        require(chunkIndex >= 0 && pageChunkIndex >= 0) { "chunk indexes must be non-negative" }
        require(utf8Bytes > 0 && utf8Bytes == text.encodeToByteArray().size) {
            "utf8Bytes must match UTF-8 length of chunk text"
        }
    }
}

@Serializable
data class IngestedDocument(
    val documentDigest: ProvenanceDigest,
    val provenanceRoot: ProvenanceDigest,
    val sourceBytes: Int,
    val totalPages: Int,
    val ingestedPages: Int,
    val truncated: Boolean,
    val hasWordPositions: Boolean,
    val readerName: String,
    val chunks: List<DocumentChunk>,
) {
    val totalTextBytes: Int
        get() = chunks.sumOf(DocumentChunk::utf8Bytes)

    fun verifyProvenance(rawBytes: ByteArray? = null): ProvenanceVerification =
        DocumentProvenance.verify(this, rawBytes)
}

@Serializable
enum class IngestionRejection {
    NotAPdf,
    InputTooLarge,
    Unreadable,
    WordPositionsUnavailable,
}

sealed interface IngestionOutcome {
    data class Ready(val document: IngestedDocument) : IngestionOutcome

    data object NeedsPassword : IngestionOutcome

    data object WrongPassword : IngestionOutcome

    data object BlankDocument : IngestionOutcome

    data class Rejected(val reason: IngestionRejection, val detail: String) : IngestionOutcome
}

/**
 * Bounded AI document ingestion contract turning raw PDF bytes (optionally password-protected)
 * into deterministic, UTF-8 byte-bounded page chunks with cryptographic provenance digests.
 */
interface DocumentIngestion {
    val capabilities: PdfReaderCapabilities

    suspend fun ingest(
        bytes: ByteArray,
        password: String? = null,
        limits: IngestionLimits = IngestionLimits(),
    ): IngestionOutcome
}

class BoundedPdfIngestion(
    private val reader: PdfReader,
) : DocumentIngestion {
    override val capabilities: PdfReaderCapabilities
        get() = reader.capabilities

    override suspend fun ingest(
        bytes: ByteArray,
        password: String?,
        limits: IngestionLimits,
    ): IngestionOutcome {
        var phase = IngestionPhase.Queued
        val preflightFailure = preflightCheck(bytes, limits)
        if (preflightFailure != null) {
            IngestionLifecycle.step(phase, IngestionLifecycle.rejectBeforeRead)
            return preflightFailure
        }
        phase = IngestionLifecycle.step(phase, IngestionLifecycle.beginRead)
        val documentDigest = ProvenanceDigest.forDocument(bytes)
        return when (val read = reader.read(bytes, password)) {
            PdfRead.NeedsPassword -> {
                IngestionLifecycle.step(phase, IngestionLifecycle.lock)
                IngestionOutcome.NeedsPassword
            }

            PdfRead.WrongPassword -> {
                IngestionLifecycle.step(phase, IngestionLifecycle.lock)
                IngestionOutcome.WrongPassword
            }

            PdfRead.Unreadable -> {
                IngestionLifecycle.step(phase, IngestionLifecycle.rejectRead)
                IngestionOutcome.Rejected(IngestionRejection.Unreadable, "PDF could not be parsed")
            }

            is PdfRead.Read -> finalizeIngestion(phase, documentDigest, bytes.size, read.text, limits)
        }
    }

    private fun preflightCheck(bytes: ByteArray, limits: IngestionLimits): IngestionOutcome.Rejected? = when {
        bytes.size > limits.maxInputBytes ->
            IngestionOutcome.Rejected(
                IngestionRejection.InputTooLarge,
                "Input size ${bytes.size} exceeds limit ${limits.maxInputBytes} bytes",
            )

        !isPdf(bytes) ->
            IngestionOutcome.Rejected(IngestionRejection.NotAPdf, "Input does not contain a PDF header")

        limits.requireWordPositions && !reader.capabilities.supportsWordPositions ->
            IngestionOutcome.Rejected(
                IngestionRejection.WordPositionsUnavailable,
                "Reader '${reader.capabilities.readerName}' does not emit word positions",
            )

        else -> null
    }

    private fun finalizeIngestion(
        currentPhase: IngestionPhase,
        documentDigest: ProvenanceDigest,
        sourceBytes: Int,
        pdfText: PdfText,
        limits: IngestionLimits,
    ): IngestionOutcome {
        if (pdfText.isBlank) {
            IngestionLifecycle.step(currentPhase, IngestionLifecycle.rejectRead)
            return IngestionOutcome.BlankDocument
        }
        val phase = IngestionLifecycle.step(currentPhase, IngestionLifecycle.beginChunking)
        val hasPositions = pdfText.pages.any { it.words.isNotEmpty() }
        if (limits.requireWordPositions && !hasPositions) {
            IngestionLifecycle.step(phase, IngestionLifecycle.rejectChunking)
            return IngestionOutcome.Rejected(
                IngestionRejection.WordPositionsUnavailable,
                "Extracted pages did not contain positioned words",
            )
        }
        val document = buildIngestedDocument(documentDigest, sourceBytes, pdfText, limits, hasPositions)
        IngestionLifecycle.step(phase, IngestionLifecycle.finish)
        return IngestionOutcome.Ready(document)
    }

    private fun buildIngestedDocument(
        documentDigest: ProvenanceDigest,
        sourceBytes: Int,
        pdfText: PdfText,
        limits: IngestionLimits,
        hasPositions: Boolean,
    ): IngestedDocument {
        val candidatePages = pdfText.pages.take(limits.maxPages)
        var truncated = pdfText.pages.size > limits.maxPages
        val chunks = mutableListOf<DocumentChunk>()
        var ingestedPages = 0
        var usedTextBytes = 0
        for (page in candidatePages) {
            if (chunks.size >= limits.maxTotalChunks || usedTextBytes >= limits.maxTotalTextBytes) {
                truncated = true
                break
            }
            val pageSlices = PageChunker.chunk(page, limits.maxChunkBytes)
            val appended = appendPageSlices(documentDigest, page.number, pageSlices, chunks, limits, usedTextBytes)
            usedTextBytes = appended.usedTextBytes
            if (appended.truncated) {
                truncated = true
                if (appended.addedCount > 0) ingestedPages += 1
                break
            }
            ingestedPages += 1
        }
        val root = ProvenanceDigest.forRoot(documentDigest, chunks.map(DocumentChunk::digest))
        return IngestedDocument(
            documentDigest = documentDigest,
            provenanceRoot = root,
            sourceBytes = sourceBytes,
            totalPages = pdfText.pages.size,
            ingestedPages = ingestedPages,
            truncated = truncated,
            hasWordPositions = hasPositions,
            readerName = reader.capabilities.readerName,
            chunks = chunks,
        )
    }

    private fun appendPageSlices(
        documentDigest: ProvenanceDigest,
        pageNumber: Int,
        pageSlices: List<PageSlice>,
        chunks: MutableList<DocumentChunk>,
        limits: IngestionLimits,
        initialUsedBytes: Int,
    ): PageAppendResult {
        var usedTextBytes = initialUsedBytes
        var addedCount = 0
        for ((pageChunkIndex, slice) in pageSlices.withIndex()) {
            val exceedsCount = chunks.size >= limits.maxTotalChunks
            val exceedsBytes = usedTextBytes + slice.utf8Bytes > limits.maxTotalTextBytes
            if (exceedsCount || exceedsBytes) {
                return PageAppendResult(usedTextBytes, addedCount, truncated = true)
            }
            val chunkIndex = chunks.size
            val chunkDigest = ProvenanceDigest.forChunk(
                documentDigest = documentDigest,
                pageNumber = pageNumber,
                chunkIndex = chunkIndex,
                pageChunkIndex = pageChunkIndex,
                text = slice.text,
            )
            chunks += DocumentChunk(
                documentDigest = documentDigest,
                pageNumber = pageNumber,
                chunkIndex = chunkIndex,
                pageChunkIndex = pageChunkIndex,
                text = slice.text,
                utf8Bytes = slice.utf8Bytes,
                words = slice.words,
                digest = chunkDigest,
            )
            usedTextBytes += slice.utf8Bytes
            addedCount += 1
        }
        return PageAppendResult(usedTextBytes, addedCount, truncated = false)
    }

    private data class PageAppendResult(
        val usedTextBytes: Int,
        val addedCount: Int,
        val truncated: Boolean,
    )
}

fun PdfReader.asDocumentIngestion(): DocumentIngestion = BoundedPdfIngestion(this)

var Feature.documentIngestion by CreateSlot<DocumentIngestion>()
