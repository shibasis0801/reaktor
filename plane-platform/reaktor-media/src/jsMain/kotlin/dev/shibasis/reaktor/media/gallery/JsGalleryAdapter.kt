package dev.shibasis.reaktor.media.gallery

import dev.shibasis.reaktor.media.pickFile
import dev.shibasis.reaktor.media.pickFiles
import dev.shibasis.reaktor.media.readPickedFile

class JsGalleryAdapter internal constructor(
    private val scope: dynamic,
) : GalleryAdapter<Unit>(Unit) {
    constructor() : this(js("globalThis"))

    override suspend fun pickImage(): MediaPick? = pickFile(
        accept = "image/*",
        fallbackMimeType = "image/*",
        readLimit = minOf(readLimit, MaxGalleryPhotoBytes),
        preparePhoto = true,
        scope = scope,
    )

    override suspend fun pickMultipleImages(limit: Int): List<MediaPick> {
        val selected = pickFiles(accept = "image/*", multiple = limit > 1, scope = scope)
        if (selected.isEmpty()) return emptyList()
        return prepareGalleryPhotos(selected, limit, minOf(readLimit, MaxGalleryPhotoBytes)) { file, remaining ->
            readPickedFile(
                file = file,
                fallbackMimeType = "image/*",
                readLimit = remaining,
                preparePhoto = true,
                scope = scope,
            )
        }
    }

    override suspend fun pickVideo(): MediaPick? = pickFile(
        accept = "video/*",
        fallbackMimeType = "video/mp4",
        readLimit = readLimit,
        preparePhoto = false,
        scope = scope,
    )
}
