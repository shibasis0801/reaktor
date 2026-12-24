package dev.shibasis.reaktor.pdf

import dev.shibasis.reaktor.state.assertValid
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DocumentIngestionTest {
    private class StubReader(
        override val capabilities: PdfReaderCapabilities,
        private val onRead: (ByteArray, String?) -> PdfRead,
    ) : PdfReader {
        override suspend fun text(bytes: ByteArray): PdfText? = (read(bytes) as? PdfRead.Read)?.text

        override suspend fun read(bytes: ByteArray, password: String?): PdfRead = onRead(bytes, password)
    }

    @Test
    fun ingestionLifecycleStateMachineIsValidAndMinimal() {
        val exploration = IngestionLifecycle.assertValid()
        assertEquals(
            listOf(IngestionLifecycle.beginRead, IngestionLifecycle.beginChunking, IngestionLifecycle.finish),
            exploration.shortestPath(IngestionPhase.Completed)?.map { it.move },
        )
        assertEquals(
            listOf(IngestionLifecycle.beginRead, IngestionLifecycle.lock),
            exploration.shortestPath(IngestionPhase.Locked)?.map { it.move },
        )
    }

    @Test
    fun provenanceDigestMatchesStandardSha256VectorsAndDetectsTampering() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            ProvenanceDigest.sha256(ByteArray(0)).hex,
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ProvenanceDigest.sha256("abc").hex,
        )
        val docA = ProvenanceDigest.forDocument("%PDF-1.7\nA".encodeToByteArray())
        val docB = ProvenanceDigest.forDocument("%PDF-1.7\nB".encodeToByteArray())
        assertNotEquals(docA, docB)
        assertTrue(docA.uri.startsWith("sha256:"))

        val chunk1 = ProvenanceDigest.forChunk(docA, pageNumber = 1, chunkIndex = 0, pageChunkIndex = 0, text = "hello")
        val chunk2 = ProvenanceDigest.forChunk(
            documentDigest = docA,
            pageNumber = 1,
            chunkIndex = 0,
            pageChunkIndex = 0,
            text = "hello!",
        )
        assertNotEquals(chunk1, chunk2)
        assertNotEquals(ProvenanceDigest.forRoot(docA, listOf(chunk1)), ProvenanceDigest.forRoot(docA, listOf(chunk2)))
    }

    @Test
    fun chunksRespectStrictUtf8ByteBoundsIncludingMultibyteCharacters() = runTest {
        val pdfBytes = "%PDF-1.7\nmultibyte-fixture".encodeToByteArray()
        val rockets = "\uD83D\uDE80".repeat(5)
        val japanese = "\u65E5\u672C\u8A9E\u30C6\u30B9\u30C8"
        val unicodeLine = "alpha $rockets $japanese"
        val reader = StubReader(
            PdfReaderCapabilities("stub-text", supportsPasswords = true, supportsWordPositions = false),
        ) { _, _ ->
            PdfRead.Read(PdfText(listOf(PdfPage(1, "$unicodeLine\nsecond line here"))))
        }
        val ingestion = reader.asDocumentIngestion()
        val limits = IngestionLimits(maxChunkBytes = 16)

        val first = assertIs<IngestionOutcome.Ready>(ingestion.ingest(pdfBytes, limits = limits)).document
        val second = assertIs<IngestionOutcome.Ready>(ingestion.ingest(pdfBytes, limits = limits)).document

        assertEquals(first, second)
        assertTrue(first.chunks.size >= 3)
        assertTrue(first.chunks.all { it.utf8Bytes in 1..16 })
        assertTrue(first.chunks.all { it.utf8Bytes == it.text.encodeToByteArray().size })
        assertTrue(first.chunks.none { it.text.first().isLowSurrogate() || it.text.last().isHighSurrogate() })
        assertFalse(first.hasWordPositions)
        assertFalse(first.truncated)
    }

    @Test
    fun enforcesPreflightPasswordCapabilityAndTruncationLimits() = runTest {
        val pdfBytes = "%PDF-1.7\nlocked".encodeToByteArray()
        val lockedReader = StubReader(
            PdfReaderCapabilities("stub-locked", supportsPasswords = true, supportsWordPositions = false),
        ) { _, password ->
            when (password) {
                null -> PdfRead.NeedsPassword

                "open-sesame" -> PdfRead.Read(
                    PdfText(
                        listOf(
                            PdfPage(1, "page one text"),
                            PdfPage(2, "page two text"),
                            PdfPage(3, "page three text"),
                        ),
                    ),
                )

                else -> PdfRead.WrongPassword
            }
        }
        val ingestion = lockedReader.asDocumentIngestion()

        val notPdf = assertIs<IngestionOutcome.Rejected>(ingestion.ingest("plain text".encodeToByteArray()))
        assertEquals(IngestionRejection.NotAPdf, notPdf.reason)

        val oversized = assertIs<IngestionOutcome.Rejected>(
            ingestion.ingest(pdfBytes, limits = IngestionLimits(maxInputBytes = 4)),
        )
        assertEquals(IngestionRejection.InputTooLarge, oversized.reason)

        val noPositions = assertIs<IngestionOutcome.Rejected>(
            ingestion.ingest(pdfBytes, password = "open-sesame", limits = IngestionLimits(requireWordPositions = true)),
        )
        assertEquals(IngestionRejection.WordPositionsUnavailable, noPositions.reason)

        assertEquals(IngestionOutcome.NeedsPassword, ingestion.ingest(pdfBytes))
        assertEquals(IngestionOutcome.WrongPassword, ingestion.ingest(pdfBytes, password = "wrong"))

        val capped = assertIs<IngestionOutcome.Ready>(
            ingestion.ingest(pdfBytes, password = "open-sesame", limits = IngestionLimits(maxPages = 2)),
        ).document
        assertEquals(3, capped.totalPages)
        assertEquals(2, capped.ingestedPages)
        assertTrue(capped.truncated)
        assertEquals(listOf(1, 2), capped.chunks.map { it.pageNumber })
    }

    @Test
    fun preservesPositionedWordsPerChunkAndSerializesCleanly() = runTest {
        val pdfBytes = "%PDF-1.7\ntable".encodeToByteArray()
        val words = listOf(
            PdfWord("Date", 72f, 90f, 100f, 102f),
            PdfWord("Amount", 200f, 90f, 250f, 102f),
            PdfWord("2026-12-10", 72f, 110f, 140f, 122f),
            PdfWord("450.00", 200f, 110f, 245f, 122f),
        )
        val reader = StubReader(
            PdfReaderCapabilities("stub-positioned", supportsPasswords = true, supportsWordPositions = true),
        ) { _, _ ->
            PdfRead.Read(PdfText(listOf(PdfPage(1, "Date Amount\n2026-12-10 450.00", words))))
        }
        val limits = IngestionLimits(maxChunkBytes = 18, requireWordPositions = true)
        val outcome = reader.asDocumentIngestion().ingest(pdfBytes, limits = limits)
        val doc = assertIs<IngestionOutcome.Ready>(outcome).document

        assertTrue(doc.hasWordPositions)
        assertTrue(doc.chunks.size >= 2)
        assertTrue(doc.chunks.all { it.utf8Bytes <= 18 && it.words.isNotEmpty() })
        assertEquals(words.map { it.text }, doc.chunks.flatMap { it.words }.map { it.text })

        val encoded = Json.encodeToString(IngestedDocument.serializer(), doc)
        val roundTripped = Json.decodeFromString(IngestedDocument.serializer(), encoded)
        assertEquals(doc, roundTripped)
        assertEquals(ProvenanceVerification.Valid, roundTripped.verifyProvenance(pdfBytes))
    }

    @Test
    fun enforcesTotalTextByteCapVerifiesProvenanceTamperingAndExtractsCitationsAndRows() = runTest {
        val pdfBytes = "%PDF-1.7\nbudget-and-provenance".encodeToByteArray()
        val words = listOf(
            PdfWord("Date", 72f, 90f, 100f, 102f),
            PdfWord("Narration", 160f, 90f, 220f, 102f),
            PdfWord("Amount", 360f, 90f, 410f, 102f),
            PdfWord("2026-12-10", 72f, 110f, 130f, 122f),
            PdfWord("UPI", 160f, 110f, 180f, 122f),
            PdfWord("COFFEE", 184f, 110f, 230f, 122f),
            PdfWord("450.00", 360f, 110f, 405f, 122f),
        )
        val page = PdfPage(1, "Date Narration Amount\n2026-12-10 UPI COFFEE 450.00", words)
        val reader = StubReader(
            PdfReaderCapabilities("stub-positioned", supportsPasswords = true, supportsWordPositions = true),
        ) { _, _ -> PdfRead.Read(PdfText(listOf(page, page.copy(number = 2)))) }

        val bounded = assertIs<IngestionOutcome.Ready>(
            reader.asDocumentIngestion().ingest(
                pdfBytes,
                limits = IngestionLimits(maxChunkBytes = 24, maxTotalTextBytes = 40),
            ),
        ).document
        assertTrue(bounded.truncated)
        assertTrue(bounded.totalTextBytes <= 40)
        assertEquals(ProvenanceVerification.Valid, bounded.verifyProvenance(pdfBytes))

        val tamperedText = bounded.copy(
            chunks = listOf(bounded.chunks.first().copy(text = "tampered", utf8Bytes = 8)) + bounded.chunks.drop(1),
        )
        assertIs<ProvenanceVerification.Invalid>(tamperedText.verifyProvenance())
        assertIs<ProvenanceVerification.Invalid>(bounded.verifyProvenance("%PDF-1.7\nother".encodeToByteArray()))

        val citation = bounded.chunks.first().citation()
        assertEquals(bounded.documentDigest, citation.documentDigest)
        assertEquals(1, citation.pageNumber)
        assertTrue(citation.bounds != null && citation.bounds.left == 72f)

        val rows = PositionedRows.extract(page)
        assertEquals(2, rows.size)
        assertEquals(listOf("Date", "Narration", "Amount"), rows[0].cells)
        assertEquals(listOf("2026-12-10", "UPI COFFEE", "450.00"), rows[1].cells)
    }
}
