package dev.shibasis.reaktor.media.gallery

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import dev.shibasis.reaktor.core.extensions.getResultFromActivity
import dev.shibasis.reaktor.media.bytes
import dev.shibasis.reaktor.media.displayName
import dev.shibasis.reaktor.media.photo
import dev.shibasis.reaktor.media.pick
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AndroidGalleryAdapter(
    activity: ComponentActivity,
) : GalleryAdapter<ComponentActivity>(activity) {
    override suspend fun pickImage(): MediaPick? {
        val activity = controller ?: return null
        val uri = activity.pickImageUri() ?: return null
        return withContext(Dispatchers.IO) {
            val resolver = activity.contentResolver
            val limit = minOf(readLimit, MaxGalleryPhotoBytes)
            val picked = resolver.pick(uri, resolver.getType(uri) ?: "image/*", resolver.displayName(uri), limit)
                ?: return@withContext null
            if (picked.bytes.isEmpty()) picked else photo(picked.bytes, picked.mimeType, picked.suggestedName)
        }
    }

    override suspend fun pickMultipleImages(limit: Int): List<MediaPick> {
        val activity = controller ?: return emptyList()
        val uris = if (limit == 1) {
            listOfNotNull(activity.pickImageUri())
        } else {
            activity.getResultFromActivity(
                ActivityResultContracts.PickMultipleVisualMedia(limit),
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        }
        return withContext(Dispatchers.IO) {
            val resolver = activity.contentResolver
            prepareGalleryPhotos(uris, limit, minOf(readLimit, MaxGalleryPhotoBytes)) { uri, remaining ->
                val picked = resolver.pick(uri, resolver.getType(uri) ?: "image/*", resolver.displayName(uri), remaining)
                picked?.takeIf { it.bytes.isNotEmpty() }?.let { photo(it.bytes, it.mimeType, it.suggestedName) }
            }
        }
    }

    override suspend fun pickVideo(): MediaPick? {
        val activity = controller ?: return null
        val uri: Uri = activity.getResultFromActivity(
            ActivityResultContracts.PickVisualMedia(),
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly),
        ) ?: return null

        return withContext(Dispatchers.IO) { activity.prepareVideo(uri, readLimit) }
    }
}

private suspend fun ComponentActivity.pickImageUri(): Uri? = getResultFromActivity(
    ActivityResultContracts.PickVisualMedia(),
    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
)
