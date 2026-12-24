package dev.shibasis.reaktor.pdf.box

import android.content.Context
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import dev.shibasis.reaktor.pdf.PdfGlyph
import dev.shibasis.reaktor.pdf.PdfPage
import dev.shibasis.reaktor.pdf.PdfRead
import dev.shibasis.reaktor.pdf.PdfReader
import dev.shibasis.reaktor.pdf.PdfReaderCapabilities
import dev.shibasis.reaktor.pdf.PdfText
import dev.shibasis.reaktor.pdf.PdfWords
import dev.shibasis.reaktor.pdf.isPdf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reads PDF text, and where each word sits, with PdfBox-Android: every Android version, locked
 * files given their password. The same reading as `PdfBoxReader` on the JVM, through Android's
 * port of the library, so a table reads alike on a phone and in a test.
 *
 * Parsing runs in this process, in Java, on a file from somewhere else. A malformed file ends in
 * [PdfRead.Unreadable]; a very large one costs memory while it is read.
 */
class PdfBoxAndroidReader(context: Context) : PdfReader {
    override val capabilities: PdfReaderCapabilities = PdfBoxAndroidCapabilities

    init {
        // Glyph lists and character maps come from the library's assets; it finds them through the
        // application's context, held for the life of the process.
        PDFBoxResourceLoader.init(context.applicationContext)
    }

    override suspend fun text(bytes: ByteArray): PdfText? = (read(bytes) as? PdfRead.Read)?.text

    override suspend fun read(bytes: ByteArray, password: String?): PdfRead {
        if (!isPdf(bytes)) return PdfRead.Unreadable
        return withContext(Dispatchers.IO) {
            try {
                // An empty password opens a file locked only against changes, which is most of them.
                PDDocument.load(bytes, password.orEmpty()).use { document -> PdfRead.Read(PdfText(pages(document))) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (locked: InvalidPasswordException) {
                if (password == null) PdfRead.NeedsPassword else PdfRead.WrongPassword
            } catch (unreadable: Exception) {
                PdfRead.Unreadable
            }
        }
    }

    private fun pages(document: PDDocument): List<PdfPage> = (1..document.numberOfPages).map { number ->
        val stripper = Placing().apply {
            sortByPosition = true
            startPage = number
            endPage = number
        }
        val text = stripper.getText(document).trim()
        PdfPage(number, text, PdfWords.of(stripper.glyphs))
    }

    /** The stripper, also keeping each glyph's box, measured from the top of the page. */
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
            glyphs += PdfGlyph(" ", 0f, 0f, 0f, 0f)
        }
    }
}
