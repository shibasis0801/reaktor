package dev.shibasis.reaktor.pdf

import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import kotlinx.serialization.Serializable

/**
 * The words on one page, in reading order as far as the file allows. [number] counts from one.
 *
 * [words] says where each word sits, for a reader that can tell: rebuilding a table's rows and
 * columns needs positions, and reading order alone loses which column a number was in. Empty from
 * a reader that can't (see [PdfReader]'s table).
 */
data class PdfPage(val number: Int, val text: String, val words: List<PdfWord> = emptyList())

/**
 * One word on a page and the box around it, in points (1/72 inch) from the page's top-left corner,
 * so [top] grows down the page. A word is a run of glyphs with no space and no gap between them.
 */
@Serializable
data class PdfWord(val text: String, val left: Float, val top: Float, val right: Float, val bottom: Float)

@Serializable
data class PdfReaderCapabilities(
    val readerName: String = "unknown",
    val supportsPasswords: Boolean = false,
    val supportsWordPositions: Boolean = false,
)

/** What came of opening a PDF that may be locked. */
sealed interface PdfRead {
    data class Read(val text: PdfText) : PdfRead

    /** Locked, and no password was given. */
    data object NeedsPassword : PdfRead

    /** Locked, and the password given does not open it. */
    data object WrongPassword : PdfRead

    /** Not a PDF, damaged past opening, or nothing on this platform can read it. */
    data object Unreadable : PdfRead
}

/** What a PDF says, page by page. */
data class PdfText(val pages: List<PdfPage>) {
    /**
     * True for a PDF that opened and has no words in it — a scan, nearly always. Pictures of pages
     * are a different problem from text in pages, and a caller should be able to tell "this could
     * not be opened" from "this was opened and there is nothing to read".
     */
    val isBlank: Boolean get() = pages.all { it.text.isBlank() }
}

/**
 * Reads the text out of a PDF.
 *
 * Text only. Showing a page is a different capability with a different cost, and an app that wants
 * to search what it holds, or quote from it, needs the words and not the pixels.
 *
 * An interface with a slot rather than an `expect`, because not being able to is a normal state:
 * Android's own reader starts at version 15, and the one that reaches older phones costs megabytes
 * an app may not want. A caller reads `Feature.Pdf ?: return` and carries on with a document it
 * cannot read, which is where it was before this module existed.
 *
 * | Platform | Reader | Passwords | Word positions | Notes |
 * |---|---|---|---|---|
 * | JVM | `PdfBoxReader` | yes | yes | Apache PDFBox |
 * | Android | `AndroidPdfReader` | yes | no | The platform's own, from API 35. Below that, [text] is null. The platform gives a page's text as one block, with no positions |
 * | Android | `reaktor-pdf-box` | yes | yes | PdfBox-Android, every version, a few megabytes. Its own module, so only apps that need it pay for it |
 * | Browser | `PdfJsReader` | no | no | pdf.js, on the page's own thread |
 * | iOS | `PdfKitReader` | yes | yes | PDFKit, no dependency |
 *
 * The readers do not produce identical text for the same file: they are different programs with
 * their own opinions about where a line ends, and their word boxes differ by a point or so (to the
 * baseline in one, to the descender in another). Do not compare text across devices, and do not
 * hash it; compare positions within a page, not across readers.
 */
interface PdfReader {
    val capabilities: PdfReaderCapabilities
        get() = PdfReaderCapabilities()

    /**
     * The text of the PDF in [bytes], or null when it cannot be had: these are not a PDF, the file
     * is damaged past opening, it needs a password, or this platform has no way to read one.
     *
     * Never throws for a bad file. A PDF comes from somewhere else, and one that will not open is
     * an ordinary thing to be handed.
     */
    suspend fun text(bytes: ByteArray): PdfText?

    /**
     * [text], for a PDF that may be locked, saying which of [PdfRead]'s answers it is. [password] is
     * used to open this file and kept nowhere. A reader that can't open a locked PDF answers as
     * [text] does, so a locked file is [PdfRead.Unreadable] there.
     *
     * A file locked only against changes or printing, with no password to open it, needs none here.
     */
    suspend fun read(bytes: ByteArray, password: String? = null): PdfRead =
        text(bytes)?.let { PdfRead.Read(it) } ?: PdfRead.Unreadable
}

/**
 * Whether [bytes] begin the way a PDF does.
 *
 * By content, not by name or declared type — both of those arrive with the file and are whatever
 * its sender said. The marker may sit a little way in: the format allows junk before it, and real
 * files, mostly ones that passed through a mail gateway, have some.
 */
fun isPdf(bytes: ByteArray): Boolean {
    val marker = "%PDF-"
    val last = minOf(bytes.size - marker.length, 1024)
    for (start in 0..last) {
        if (marker.indices.all { bytes[start + it] == marker[it].code.toByte() }) return true
    }
    return false
}

var Feature.Pdf by CreateSlot<PdfReader>()
