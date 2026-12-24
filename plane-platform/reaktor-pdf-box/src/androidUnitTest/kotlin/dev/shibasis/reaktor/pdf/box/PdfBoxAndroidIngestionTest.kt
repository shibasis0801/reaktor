package dev.shibasis.reaktor.pdf.box

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PdfBoxAndroidIngestionTest {
    @Test
    fun capabilitiesGuaranteePasswordsAndWordPositionsOnAndroid() {
        assertEquals("pdfbox-android", PdfBoxAndroidCapabilities.readerName)
        assertTrue(PdfBoxAndroidCapabilities.supportsPasswords)
        assertTrue(PdfBoxAndroidCapabilities.supportsWordPositions)
    }
}
