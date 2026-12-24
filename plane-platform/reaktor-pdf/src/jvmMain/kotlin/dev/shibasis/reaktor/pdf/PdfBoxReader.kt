package dev.shibasis.reaktor.pdf

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition

/** Reads PDF text, and where each word sits, with Apache PDFBox. Desktop and server. */
class PdfBoxReader : PdfReader {
    override val capabilities: PdfReaderCapabilities = PdfReaderCapabilities(
        readerName = "pdfbox-jvm",
        supportsPasswords = true,
        supportsWordPositions = true,
    )

    override suspend fun text(bytes: ByteArray): PdfText? = (read(bytes) as? PdfRead.Read)?.text

    override suspend fun read(bytes: ByteArray, password: String?): PdfRead {
        if (!isPdf(bytes)) return PdfRead.Unreadable
        return withContext(Dispatchers.IO) {
            try {
                // An empty password opens a file locked only against changes, which is most of them.
                Loader.loadPDF(bytes, password.orEmpty()).use { document -> PdfRead.Read(PdfText(pages(document))) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (locked: InvalidPasswordException) {
                if (password == null) PdfRead.NeedsPassword else PdfRead.WrongPassword
            } catch (unreadable: Exception) {
                // A truncated file, a font table that contradicts itself. PDFBox reports all of
                // them by throwing, and to a caller they are one answer.
                PdfRead.Unreadable
            }
        }
    }

    private fun pages(document: PDDocument): List<PdfPage> = (1..document.numberOfPages).map { number ->
        val stripper = Placing().apply {
            // Reading order rather than the order the file happens to draw things in, which for
            // a two-column page is frequently not the same.
            sortByPosition = true
            startPage = number
            endPage = number
        }
        val text = stripper.getText(document).trim()
        PdfPage(number, text, PdfWords.of(stripper.glyphs))
    }

    /** The stripper, also keeping each glyph's box. PDFBox measures from the top of the page already. */
    private class Placing : PDFTextStripper() {
        val glyphs = mutableListOf<PdfGlyph>()

        override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
            super.writeString(text, textPositions)
            for (position in textPositions) {
                glyphs += PdfGlyph(
                    position.unicode.orEmpty(),
                    position.xDirAdj, position.yDirAdj - position.heightDir,
                    position.xDirAdj + position.widthDirAdj, position.yDirAdj,
                )
            }
            // PDFBox writes a word at a time; where it saw a break, so do the words.
            glyphs += PdfGlyph(" ", 0f, 0f, 0f, 0f)
        }
    }
}
