package dev.shibasis.reaktor.pdf

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSMakeRange
import platform.Foundation.create
import platform.PDFKit.PDFDocument
import platform.PDFKit.PDFPage
import platform.PDFKit.kPDFDisplayBoxMediaBox

/**
 * Reads PDF text, and where each word sits, with PDFKit. No dependency: PDFKit is part of iOS.
 *
 * PDFKit gives a page's text as one string, with a space where it saw a gap and a line break
 * between lines. Each run of it between those is a word, and a selection of that run gives the
 * word's box, measured from the page's bottom-left corner and turned the other way up here.
 *
 * Not `characterBoundsAtIndex`: PDFKit counts a line break it put into the string as a character
 * there and not in its boxes, so from the second line on every box belongs to the next character.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class PdfKitReader : PdfReader {
    override val capabilities: PdfReaderCapabilities = PdfReaderCapabilities(
        readerName = "apple-pdfkit",
        supportsPasswords = true,
        supportsWordPositions = true,
    )

    override suspend fun text(bytes: ByteArray): PdfText? = (read(bytes) as? PdfRead.Read)?.text

    override suspend fun read(bytes: ByteArray, password: String?): PdfRead {
        if (!isPdf(bytes)) return PdfRead.Unreadable
        return withContext(Dispatchers.Default) {
            try {
                // A file PDFKit cannot parse ends in the catch below.
                val document = PDFDocument(data = bytes.toNSData())
                // A file locked only against changes opens unlocked; one that needs a password to be
                // read stays locked until it is given.
                when {
                    !document.isLocked() -> Unit
                    password == null -> return@withContext PdfRead.NeedsPassword
                    !document.unlockWithPassword(password) -> return@withContext PdfRead.WrongPassword
                }
                val count = document.pageCount.toInt()
                PdfRead.Read(PdfText((0 until count).map { index -> page(document.pageAtIndex(index.convert()), index + 1) }))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unreadable: Exception) {
                PdfRead.Unreadable
            }
        }
    }

    private fun page(page: PDFPage?, number: Int): PdfPage {
        val text = page?.string.orEmpty()
        if (page == null || text.isBlank()) return PdfPage(number, text.trim())
        val (boxLeft, boxTop) = page.boundsForBox(kPDFDisplayBoxMediaBox).useContents { origin.x to origin.y + size.height }
        val words = mutableListOf<PdfWord>()
        var start = 0
        while (start < text.length) {
            if (text[start].isWhitespace()) {
                start++
                continue
            }
            var end = start
            while (end < text.length && !text[end].isWhitespace()) end++
            // Kotlin's string and PDFKit's count the same UTF-16 units.
            page.selectionForRange(NSMakeRange(start.convert(), (end - start).convert()))?.boundsForPage(page)?.useContents {
                words += PdfWord(
                    text.substring(start, end),
                    (origin.x - boxLeft).toFloat(), (boxTop - origin.y - size.height).toFloat(),
                    (origin.x + size.width - boxLeft).toFloat(), (boxTop - origin.y).toFloat(),
                )
            }
            start = end
        }
        return PdfPage(number, text.trim(), words)
    }

    private fun ByteArray.toNSData(): NSData = usePinned { pinned ->
        NSData.create(bytes = pinned.addressOf(0), length = size.convert())
    }
}
