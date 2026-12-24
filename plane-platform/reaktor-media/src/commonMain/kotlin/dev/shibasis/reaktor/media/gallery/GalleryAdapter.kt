package dev.shibasis.reaktor.media.gallery

import dev.shibasis.reaktor.core.framework.Adapter
import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature

data class MediaPick(
    val bytes: ByteArray,
    val mimeType: String,
    val suggestedName: String? = null,
    val durationMillis: Long? = null,
    val thumbnail: ByteArray? = null,
    val width: Int? = null,
    val height: Int? = null,
    val size: Long = bytes.size.toLong(),
)

const val PHOTO_EDGE = 2048
const val PHOTO_QUALITY = 85

internal const val MaxGalleryPhotos = 10
internal const val MaxGalleryPhotoBytes = 50L * 1024 * 1024
internal const val THUMBNAIL_EDGE = 480
internal const val THUMBNAIL_QUALITY = 80

abstract class GalleryAdapter<Controller>(
    controller: Controller,
) : Adapter<Controller>(controller) {
    var readLimit: Long = Long.MAX_VALUE

    abstract suspend fun pickImage(): MediaPick?

    suspend fun pickImages(limit: Int = MaxGalleryPhotos): List<MediaPick> =
        when (val count = limit.coerceIn(0, MaxGalleryPhotos)) {
            0 -> emptyList()
            else -> pickMultipleImages(count)
        }

    protected open suspend fun pickMultipleImages(limit: Int): List<MediaPick> =
        listOfNotNull(pickImage()?.takeIf { it.bytes.size.toLong() in 1L..minOf(readLimit, MaxGalleryPhotoBytes) })

    open suspend fun pickVideo(): MediaPick? = null
}

internal suspend fun <Selection> prepareGalleryPhotos(
    selections: List<Selection>,
    limit: Int,
    maximumBytes: Long,
    prepare: suspend (Selection, remaining: Long) -> MediaPick?,
): List<MediaPick> = buildList {
    var remaining = maximumBytes
    for (selection in selections.take(limit)) {
        if (remaining <= 0) break
        val photo = prepare(selection, remaining) ?: continue
        if (photo.bytes.isEmpty() || photo.bytes.size > remaining) continue
        add(photo)
        remaining -= photo.bytes.size
    }
}

var Feature.Gallery by CreateSlot<GalleryAdapter<*>>()
