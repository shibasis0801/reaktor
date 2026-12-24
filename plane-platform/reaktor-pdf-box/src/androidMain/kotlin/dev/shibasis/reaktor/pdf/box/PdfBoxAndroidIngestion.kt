package dev.shibasis.reaktor.pdf.box

import android.content.Context
import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.pdf.DocumentIngestion
import dev.shibasis.reaktor.pdf.Pdf
import dev.shibasis.reaktor.pdf.PdfReaderCapabilities
import dev.shibasis.reaktor.pdf.asDocumentIngestion
import dev.shibasis.reaktor.pdf.documentIngestion

val PdfBoxAndroidCapabilities: PdfReaderCapabilities = PdfReaderCapabilities(
    readerName = "pdfbox-android",
    supportsPasswords = true,
    supportsWordPositions = true,
)

/**
 * Android AI document ingestion entry point backed by [PdfBoxAndroidReader], guaranteeing
 * password-protected PDF unlocking and word-position extraction across all Android API levels.
 */
class PdfBoxAndroidIngestion(
    private val reader: PdfBoxAndroidReader,
) : DocumentIngestion by reader.asDocumentIngestion() {
    constructor(context: Context) : this(PdfBoxAndroidReader(context))
}

fun PdfBoxAndroidReader.documentIngestion(): DocumentIngestion = PdfBoxAndroidIngestion(this)

fun installPdfBoxAndroid(context: Context): PdfBoxAndroidIngestion {
    val reader = PdfBoxAndroidReader(context)
    val ingestion = PdfBoxAndroidIngestion(reader)
    Feature.Pdf = reader
    Feature.documentIngestion = ingestion
    return ingestion
}
