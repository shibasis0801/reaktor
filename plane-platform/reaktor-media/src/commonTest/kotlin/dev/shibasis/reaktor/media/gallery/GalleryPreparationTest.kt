package dev.shibasis.reaktor.media.gallery

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class GalleryPreparationTest {
    @Test
    fun routesSingleSelectionThroughBatchPreparation() = runTest {
        val adapter = object : GalleryAdapter<Unit>(Unit) {
            override suspend fun pickImage(): MediaPick? = error("Legacy picker was used")

            override suspend fun pickMultipleImages(limit: Int): List<MediaPick> =
                List(limit) { MediaPick(ByteArray(1), "image/jpeg") }
        }
        assertEquals(0, adapter.pickImages(0).size)
        assertEquals(1, adapter.pickImages(1).size)
        assertEquals(10, adapter.pickImages(15).size)
    }

    @Test
    fun keepsPickerOrderAndCapsFallbackSelectionsAtTen() = runTest {
        val selected = prepareGalleryPhotos((0..14).toList(), 10, 100) { index, _ ->
            MediaPick(ByteArray(2), "image/jpeg", "$index.jpg")
        }
        assertEquals((0..9).map { "$it.jpg" }, selected.map { it.suggestedName })
    }

    @Test
    fun stopsAtTheAggregateBoundAndSkipsUnavailablePhotos() = runTest {
        val attempts = mutableListOf<Pair<Int, Long>>()
        val selected = prepareGalleryPhotos((0..7).toList(), 10, 6) { index, remaining ->
            attempts += index to remaining
            when (index) {
                0 -> null
                1 -> MediaPick(ByteArray(7), "image/jpeg")
                else -> MediaPick(ByteArray(3), "image/jpeg", "$index.jpg")
            }
        }
        assertEquals(listOf(0 to 6L, 1 to 6L, 2 to 6L, 3 to 3L), attempts)
        assertEquals(listOf("2.jpg", "3.jpg"), selected.map { it.suggestedName })
    }

    @Test
    fun alignsVideoDimensionsAndBudgetsAudioAcrossLongerClips() {
        val portrait = assertNotNull(videoEncoding(2160, 3840, 60_000_000, 60, 50L * 1024 * 1024, 160_000))
        assertEquals(VideoEncoding(720, 1280, 3_000_000, 30), portrait)
        val long = assertNotNull(videoEncoding(1920, 1080, 600_000_000, 30, 50L * 1024 * 1024, 160_000))
        assertEquals(640, long.width)
        assertEquals(360, long.height)
        assertEquals(483_126, long.bitrate)
        assertNull(videoEncoding(1920, 1080, 600_000_000, 30, 1024 * 1024L, 160_000))
        assertNull(videoEncoding(1920, 1080, 0, 30, 50L * 1024 * 1024, 160_000))
    }
}
