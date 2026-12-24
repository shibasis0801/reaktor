package dev.shibasis.reaktor.io

import dev.shibasis.reaktor.io.adapters.MediaDestination
import dev.shibasis.reaktor.io.adapters.ShareAdapter
import dev.shibasis.reaktor.io.adapters.SharePayload
import dev.shibasis.reaktor.io.adapters.mediaDestinationFor
import dev.shibasis.reaktor.io.adapters.normalizedMimeType
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ShareAdapterSaveTest {
    private class ShareOnlyAdapter : ShareAdapter<Unit>(Unit) {
        override suspend fun shareFile(payload: SharePayload): Boolean = true
        override suspend fun shareText(text: String, title: String?, subject: String?): Boolean = true
    }

    @Test
    fun baseShareAdapterSaveFileDefaultsToFalse() = runTest {
        val adapter = ShareOnlyAdapter()
        assertFalse(adapter.saveFile(SharePayload("photo.jpg", byteArrayOf(1, 2, 3), "image/jpeg")))
    }

    @Test
    fun mimeNormalizationAndDestinationClassification() {
        assertEquals("image/jpeg", normalizedMimeType(" IMAGE/JPEG ; charset=binary "))
        assertEquals("application/octet-stream", normalizedMimeType("   "))
        assertEquals(MediaDestination.Images, mediaDestinationFor("image/png"))
        assertEquals(MediaDestination.Images, mediaDestinationFor("IMAGE/WEBP; foo=bar"))
        assertEquals(MediaDestination.Video, mediaDestinationFor("video/mp4"))
        assertEquals(MediaDestination.Downloads, mediaDestinationFor("application/pdf"))
        assertEquals(MediaDestination.Downloads, mediaDestinationFor(""))
    }
}
