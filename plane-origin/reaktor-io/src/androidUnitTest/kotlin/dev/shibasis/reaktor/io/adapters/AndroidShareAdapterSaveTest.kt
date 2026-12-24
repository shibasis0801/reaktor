package dev.shibasis.reaktor.io.adapters

import java.io.File
import java.nio.file.Files
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals

class AndroidShareAdapterSaveTest {
    @Test
    fun relativeDirectoryMatchesMediaDestination() {
        assertEquals("Pictures", AndroidShareAdapter.relativeDirectoryFor(MediaDestination.Images))
        assertEquals("Movies", AndroidShareAdapter.relativeDirectoryFor(MediaDestination.Video))
        assertEquals("Download", AndroidShareAdapter.relativeDirectoryFor(MediaDestination.Downloads))
    }

    @Test
    fun unusedFileAvoidsOverwritingExistingFiles() {
        val root = Files.createTempDirectory("android-share-save")
        val dir = root.toFile()
        try {
            val first = AndroidShareAdapter.unusedFile(dir, "photo.jpg")
            assertEquals("photo.jpg", first.name)
            first.writeBytes(byteArrayOf(1))

            val second = AndroidShareAdapter.unusedFile(dir, "photo.jpg")
            assertEquals("photo (2).jpg", second.name)
            second.writeBytes(byteArrayOf(2))

            val third = AndroidShareAdapter.unusedFile(dir, "photo.jpg")
            assertEquals("photo (3).jpg", third.name)

            val plain = File(dir, "README").apply { writeText("a") }
            assertEquals("README (2)", AndroidShareAdapter.unusedFile(dir, plain.name).name)
        } finally {
            Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}
