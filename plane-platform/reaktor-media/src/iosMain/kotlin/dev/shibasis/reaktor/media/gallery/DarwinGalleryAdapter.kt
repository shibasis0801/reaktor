package dev.shibasis.reaktor.media.gallery

import dev.shibasis.reaktor.core.util.toByteArray
import dev.shibasis.reaktor.media.copyToTemporary
import dev.shibasis.reaktor.media.durationMillis
import dev.shibasis.reaktor.media.isIOSVersionAtLeast
import dev.shibasis.reaktor.media.photo
import dev.shibasis.reaktor.media.readBytes
import dev.shibasis.reaktor.media.remove
import dev.shibasis.reaktor.media.temporaryUrl
import dev.shibasis.reaktor.media.topViewController
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVAsset
import platform.AVFoundation.AVAssetExportPresetMediumQuality
import platform.AVFoundation.AVAssetExportSession
import platform.AVFoundation.AVAssetExportSessionStatusCompleted
import platform.AVFoundation.AVAssetImageGenerator
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVFileTypeMPEG4
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.naturalSize
import platform.AVFoundation.preferredTransform
import platform.AVFoundation.tracksWithMediaType
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGSizeApplyAffineTransform
import platform.CoreGraphics.CGSizeMake
import platform.CoreMedia.CMTimeMake
import platform.Foundation.NSData
import platform.Foundation.NSDataReadingMappedIfSafe
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSItemProvider
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfURL
import platform.PhotosUI.PHPickerConfiguration
import platform.PhotosUI.PHPickerConfigurationSelectionOrdered
import platform.PhotosUI.PHPickerFilter
import platform.PhotosUI.PHPickerResult
import platform.PhotosUI.PHPickerViewController
import platform.PhotosUI.PHPickerViewControllerDelegateProtocol
import platform.UIKit.UIAdaptivePresentationControllerDelegateProtocol
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIPresentationController
import platform.UIKit.UIViewController
import platform.UIKit.presentationController
import platform.UniformTypeIdentifiers.UTType
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class DarwinGalleryAdapter(
    private val viewControllerProvider: () -> UIViewController? = { topViewController() },
) : GalleryAdapter<Unit>(Unit) {

    private val selection = Mutex()
    private var pickerDelegate: PHPickerViewControllerDelegateProtocol? = null

    override suspend fun pickImage(): MediaPick? =
        pickProviders(PHPickerFilter.imagesFilter(), 1).firstOrNull()?.pickPhoto(minOf(readLimit, MaxGalleryPhotoBytes))

    override suspend fun pickMultipleImages(limit: Int): List<MediaPick> = pickPhotos(limit)

    private suspend fun pickPhotos(limit: Int): List<MediaPick> {
        val providers = pickProviders(PHPickerFilter.imagesFilter(), limit)
        return prepareGalleryPhotos(providers, limit, minOf(readLimit, MaxGalleryPhotoBytes)) { provider, remaining ->
            provider.pickPhoto(remaining)
        }
    }

    override suspend fun pickVideo(): MediaPick? {
        val provider = pickProviders(PHPickerFilter.videosFilter(), 1).firstOrNull() ?: return null
        val movie = provider.pickMovie() ?: return null
        val exported = temporaryUrl("reaktor-export", "mp4")
        val limit = readLimit.coerceIn(0L, Int.MAX_VALUE.toLong())
        return try {
            withContext(Dispatchers.IO) {
                if (transcode(movie.url, exported)) {
                    val pick = moviePick(exported, "video/mp4", "${movie.name}.mp4", limit)
                    if (pick != null && pick.bytes.isNotEmpty()) return@withContext pick
                }
                val extension = movie.url.pathExtension.orEmpty()
                val mimeType = UTType.typeWithFilenameExtension(extension)?.preferredMIMEType ?: "video/quicktime"
                moviePick(movie.url, mimeType, "${movie.name}.$extension", limit)
            }
        } finally {
            movie.url.remove()
            exported.remove()
        }
    }

    private suspend fun pickProviders(filter: PHPickerFilter, limit: Int): List<NSItemProvider> =
        withContext(Dispatchers.Main) {
            selection.withLock {
                suspendCancellableCoroutine { cont ->
                    val presenter = viewControllerProvider()
                    if (presenter == null) {
                        cont.resume(emptyList())
                        return@suspendCancellableCoroutine
                    }
                    val configuration = PHPickerConfiguration().apply {
                        setSelectionLimit(limit.toLong())
                        setFilter(filter)
                        if (limit > 1 && isIOSVersionAtLeast(15)) setSelection(PHPickerConfigurationSelectionOrdered)
                    }
                    val picker = PHPickerViewController(configuration = configuration)
                    val delegate = object :
                        NSObject(),
                        PHPickerViewControllerDelegateProtocol,
                        UIAdaptivePresentationControllerDelegateProtocol {
                        // A swipe down is told only to the presentation's delegate, never to the picker's.
                        override fun presentationControllerDidDismiss(
                            presentationController: UIPresentationController,
                        ) {
                            if (pickerDelegate === this) pickerDelegate = null
                            if (cont.isActive) cont.resume(emptyList())
                        }

                        override fun picker(picker: PHPickerViewController, didFinishPicking: List<*>) {
                            val providers = didFinishPicking.take(limit).filterIsInstance<PHPickerResult>().map { it.itemProvider }
                            val finish = {
                                if (pickerDelegate === this) pickerDelegate = null
                                if (cont.isActive) cont.resume(providers)
                            }
                            if (picker.presentingViewController != null) {
                                picker.dismissViewControllerAnimated(true, completion = finish)
                            } else {
                                finish()
                            }
                        }
                    }
                    pickerDelegate = delegate
                    picker.delegate = delegate
                    picker.presentationController?.delegate = delegate
                    presenter.presentViewController(picker, animated = true, completion = null)
                    cont.invokeOnCancellation {
                        dispatch_async(dispatch_get_main_queue()) {
                            if (pickerDelegate === delegate) pickerDelegate = null
                            if (picker.presentingViewController != null) {
                                picker.dismissViewControllerAnimated(true, completion = null)
                            }
                        }
                    }
                }
            }
        }
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun NSItemProvider.pickSinglePhoto(): MediaPick? = suspendCancellableCoroutine { cont ->
    val transfer = loadDataRepresentationForTypeIdentifier("public.image") { data: NSData?, _: NSError? ->
        if (cont.isActive) {
            cont.resume(data?.let { photo(it, suggestedName) ?: MediaPick(it.toByteArray(), "image/jpeg", suggestedName) })
        }
    }
    cont.invokeOnCancellation { transfer.cancel() }
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun NSItemProvider.pickPhoto(limit: Long): MediaPick? = suspendCancellableCoroutine { cont ->
    val transfer = loadFileRepresentationForTypeIdentifier("public.image") { url: NSURL?, _: NSError? ->
        if (!cont.isActive) return@loadFileRepresentationForTypeIdentifier
        val size = url?.fileSize()
        val data = if (url != null && size != null && size in 1L..limit) {
            NSData.dataWithContentsOfURL(url, options = NSDataReadingMappedIfSafe, error = null)
        } else null
        val picked = data?.takeIf { it.length.toLong() in 1L..limit }?.let {
            val type = UTType.typeWithFilenameExtension(url?.pathExtension.orEmpty())?.preferredMIMEType ?: "image/jpeg"
            photo(it, suggestedName) ?: MediaPick(it.toByteArray(), type, suggestedName)
        }
        if (cont.isActive) cont.resume(picked)
    }
    cont.invokeOnCancellation { transfer.cancel() }
}

private suspend fun NSItemProvider.pickMovie(): PickedMovie? = suspendCancellableCoroutine { cont ->
    val transfer = loadFileRepresentationForTypeIdentifier("public.movie") { url: NSURL?, _: NSError? ->
        if (!cont.isActive) return@loadFileRepresentationForTypeIdentifier
        val copy = url?.copyToTemporary("reaktor-pick", "mov")
        cont.resume(copy?.let { PickedMovie(it, suggestedName ?: "video") }) { _, value, _ -> value?.url?.remove() }
    }
    cont.invokeOnCancellation { transfer.cancel() }
}

private class PickedMovie(val url: NSURL, val name: String)

@OptIn(ExperimentalForeignApi::class)
private fun NSURL.fileSize(): Long? {
    val file = path ?: return null
    val attributes = NSFileManager.defaultManager.attributesOfItemAtPath(file, error = null)
    return when (val size = attributes?.get(NSFileSize)) {
        is NSNumber -> size.longLongValue
        is Number -> size.toLong()
        else -> null
    }
}

private suspend fun transcode(source: NSURL, target: NSURL): Boolean {
    val session = AVAssetExportSession.exportSessionWithAsset(
        AVURLAsset(uRL = source, options = null),
        AVAssetExportPresetMediumQuality,
    ) ?: return false
    session.outputURL = target
    session.outputFileType = AVFileTypeMPEG4
    session.shouldOptimizeForNetworkUse = true
    return suspendCancellableCoroutine { cont ->
        session.exportAsynchronouslyWithCompletionHandler {
            if (cont.isActive) cont.resume(session.status == AVAssetExportSessionStatusCompleted)
        }
        cont.invokeOnCancellation { session.cancelExport() }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun moviePick(url: NSURL, mimeType: String, name: String, limit: Long): MediaPick? {
    val sizeInBytes = url.fileSize() ?: return null
    if (sizeInBytes > limit) return MediaPick(ByteArray(0), mimeType, name, size = sizeInBytes)
    val bytes = url.readBytes()?.takeIf { it.isNotEmpty() && it.size <= limit } ?: return null
    val asset = AVURLAsset(uRL = url, options = null)
    val track = asset.tracksWithMediaType(AVMediaTypeVideo).firstOrNull() as? AVAssetTrack
    val size = track?.let { CGSizeApplyAffineTransform(it.naturalSize, it.preferredTransform) }
    return MediaPick(
        bytes = bytes,
        mimeType = mimeType,
        suggestedName = name,
        durationMillis = asset.durationMillis(),
        thumbnail = asset.thumbnail(),
        width = size?.useContents { abs(width).roundToInt() },
        height = size?.useContents { abs(height).roundToInt() },
    )
}

@OptIn(ExperimentalForeignApi::class)
private fun AVAsset.thumbnail(): ByteArray? {
    val generator = AVAssetImageGenerator(asset = this).apply {
        appliesPreferredTrackTransform = true
        maximumSize = CGSizeMake(THUMBNAIL_EDGE.toDouble(), THUMBNAIL_EDGE.toDouble())
    }
    val frame = generator.copyCGImageAtTime(CMTimeMake(value = 0, timescale = 1), actualTime = null, error = null) ?: return null
    val jpeg = UIImageJPEGRepresentation(UIImage(cGImage = frame), THUMBNAIL_QUALITY / 100.0)
    CGImageRelease(frame)
    return jpeg?.toByteArray()
}
