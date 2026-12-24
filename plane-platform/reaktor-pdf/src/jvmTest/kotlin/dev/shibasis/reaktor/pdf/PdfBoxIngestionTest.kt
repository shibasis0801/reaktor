package dev.shibasis.reaktor.pdf

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PdfBoxIngestionTest {
    private val ingestion = PdfBoxReader().asDocumentIngestion()

    @Test
    fun ingestsMultiPageAndPositionedTablePdfsWithDeterministicProvenance() = runTest {
        assertTrue(ingestion.capabilities.supportsPasswords)
        assertTrue(ingestion.capabilities.supportsWordPositions)

        val table = SamplePdf.placed(
            listOf(
                SamplePdf.Placed(72, 100, "Date"),
                SamplePdf.Placed(160, 100, "Narration"),
                SamplePdf.Placed(400, 100, "Withdrawal"),
                SamplePdf.Placed(72, 120, "12/11/26"),
                SamplePdf.Placed(160, 120, "COFFEE-SHOP"),
                SamplePdf.Placed(400, 120, "450.00"),
            ),
        )
        val limits = IngestionLimits(maxChunkBytes = 32, requireWordPositions = true)
        val first = assertIs<IngestionOutcome.Ready>(ingestion.ingest(table, limits = limits)).document
        val second = assertIs<IngestionOutcome.Ready>(ingestion.ingest(table, limits = limits)).document

        assertEquals(first, second)
        assertEquals(first.provenanceRoot, second.provenanceRoot)
        assertTrue(first.hasWordPositions)
        assertFalse(first.truncated)
        assertTrue(first.chunks.all { it.utf8Bytes <= 32 })
        val words = first.chunks.flatMap { it.words }.map { it.text }.toSet()
        assertTrue(setOf("Date", "Narration", "Withdrawal", "12/11/26", "COFFEE-SHOP", "450.00").all { it in words })
        assertEquals(ProvenanceVerification.Valid, first.verifyProvenance(table))

        val parsed = assertIs<PdfRead.Read>(PdfBoxReader().read(table)).text
        val rows = PositionedRows.extract(parsed.pages.single())
        assertEquals(2, rows.size)
        assertEquals(listOf("Date", "Narration", "Withdrawal"), rows[0].cells)
        assertEquals(listOf("12/11/26", "COFFEE-SHOP", "450.00"), rows[1].cells)
    }

    @Test
    fun unlocksEncryptedPdfAndReportsBlankDocumentsCleanly() = runTest {
        assertEquals(IngestionOutcome.NeedsPassword, ingestion.ingest(LockedPdf.bytes))
        assertEquals(IngestionOutcome.WrongPassword, ingestion.ingest(LockedPdf.bytes, password = "wrong-password"))

        val unlocked = assertIs<IngestionOutcome.Ready>(
            ingestion.ingest(LockedPdf.bytes, password = LockedPdf.PASSWORD),
        ).document
        assertTrue(unlocked.chunks.any { LockedPdf.SAYS in it.text })
        assertEquals(ProvenanceDigest.forDocument(LockedPdf.bytes), unlocked.documentDigest)

        val blank = SamplePdf.of(emptyList())
        assertEquals(IngestionOutcome.BlankDocument, ingestion.ingest(blank))
    }
}
