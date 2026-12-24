package dev.shibasis.reaktor.io.adapters

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile
import platform.Photos.PHAccessLevelAddOnly
import platform.Photos.PHAssetChangeRequest
import platform.Photos.PHAssetCreationRequest
import platform.Photos.PHAssetResourceCreationOptions
import platform.Photos.PHAssetResourceTypePhoto
import platform.Photos.PHAuthorizationStatusAuthorized
import platform.Photos.PHAuthorizationStatusLimited
import platform.Photos.PHPhotoLibrary
import platform.QuickLook.QLPreviewController
import platform.QuickLook.QLPreviewControllerDataSourceProtocol
import platform.QuickLook.QLPreviewItemProtocol
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.popoverPresentationController
import platform.UniformTypeIdentifiers.UTType
import platform.darwin.NSInteger
import platform.darwin.NSObject
import kotlin.coroutines.resume

/**
 * Shares through `UIActivityViewController`.
 *
 * A file rather than the raw data, deliberately. Handing `NSData` to the activity controller works,
 * but the receiving app then gets an unnamed blob: Mail attaches it as "Attachment-1", Files offers
 * no sensible name, and a backup the user meant to keep becomes unfindable. Writing to a temporary
 * file first means the name travels with it.
 */
@OptIn(ExperimentalForeignApi::class)
class DarwinShareAdapter : ShareAdapter<Unit>(Unit) {

    private var preview: PreviewSource? = null

    override suspend fun shareFile(payload: SharePayload): Boolean {
        val url = withContext(Dispatchers.Default) { write(payload) } ?: return false

        return withContext(Dispatchers.Main) {
            val presenter = topViewController() ?: return@withContext false
            val controller = UIActivityViewController(listOf(url), null)

            // An iPad refuses to present a sheet with nowhere to point it, and the refusal is a
            // crash rather than a no-op. Anchoring to the presenter's own view is the safe default.
            controller.popoverPresentationController?.sourceView = presenter.view

            presenter.presentViewController(controller, animated = true, completion = null)
            true
        }
    }

    override suspend fun shareText(text: String, title: String?, subject: String?): Boolean =
        withContext(Dispatchers.Main) {
            val presenter = topViewController() ?: return@withContext false
            val controller = UIActivityViewController(listOf(text), null)
            controller.popoverPresentationController?.sourceView = presenter.view
            presenter.presentViewController(controller, animated = true, completion = null)
            true
        }

    override suspend fun openFile(payload: SharePayload): Boolean {
        val url = withContext(Dispatchers.Default) { write(payload, previewName(payload)) } ?: return false

        return withContext(Dispatchers.Main) {
            val item = PreviewItem(url, payload.title ?: payload.fileName)
            if (!QLPreviewController.canPreviewItem(item)) return@withContext false
            val presenter = topViewController() ?: return@withContext false
            val source = PreviewSource(item)
            preview = source
            val controller = QLPreviewController()
            controller.dataSource = source
            presenter.presentViewController(controller, animated = true, completion = null)
            true
        }
    }

    override suspend fun saveFile(payload: SharePayload): Boolean {
        val destination = mediaDestinationFor(payload.mimeType)
        if (destination == MediaDestination.Downloads) return shareFile(payload)
        if (!requestPhotosAddAccess()) return false
        return when (destination) {
            MediaDestination.Images -> saveImageToPhotos(payload)
            MediaDestination.Video -> saveVideoToPhotos(payload)
            MediaDestination.Downloads -> shareFile(payload)
        }
    }

    private suspend fun requestPhotosAddAccess(): Boolean = suspendCancellableCoroutine { continuation ->
        PHPhotoLibrary.requestAuthorizationForAccessLevel(PHAccessLevelAddOnly) { status ->
            if (continuation.isActive) {
                continuation.resume(status == PHAuthorizationStatusAuthorized || status == PHAuthorizationStatusLimited)
            }
        }
    }

    private suspend fun saveImageToPhotos(payload: SharePayload): Boolean = suspendCancellableCoroutine { continuation ->
        val data = payload.bytes.toNSData()
        val fileName = safeFileName(payload.fileName)
        PHPhotoLibrary.sharedPhotoLibrary().performChanges(
            {
                val options = PHAssetResourceCreationOptions().apply {
                    originalFilename = fileName
                }
                PHAssetCreationRequest.creationRequestForAsset().addResourceWithType(
                    type = PHAssetResourceTypePhoto,
                    data = data,
                    options = options,
                )
            },
            completionHandler = { success, _ ->
                if (continuation.isActive) continuation.resume(success)
            },
        )
    }

    private suspend fun saveVideoToPhotos(payload: SharePayload): Boolean {
        val url = withContext(Dispatchers.Default) { write(payload, previewName(payload)) } ?: return false
        return suspendCancellableCoroutine { continuation ->
            PHPhotoLibrary.sharedPhotoLibrary().performChanges(
                {
                    PHAssetChangeRequest.creationRequestForAssetFromVideoAtFileURL(url)
                },
                completionHandler = { success, _ ->
                    NSFileManager.defaultManager.removeItemAtURL(url, null)
                    if (continuation.isActive) continuation.resume(success)
                },
            )
        }
    }

    private fun write(payload: SharePayload, fileName: String = payload.fileName): NSURL? {
        // Made safe first: a name with `..` in it would be written outside the temporary directory.
        val manager = NSFileManager.defaultManager
        val root = NSTemporaryDirectory() + SHARE_DIRECTORY
        manager.createDirectoryAtPath(root, withIntermediateDirectories = true, attributes = null, error = null)
        sweepStale(root)
        val subdir = "$root/${NSUUID().UUIDString}"
        manager.createDirectoryAtPath(subdir, withIntermediateDirectories = true, attributes = null, error = null)
        val path = "$subdir/${safeFileName(fileName)}"
        val data = payload.bytes.toNSData()
        if (!data.writeToFile(path, atomically = true)) return null
        val url = NSURL.fileURLWithPath(path)
        url.setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
        return url
    }

    override fun clearStagedFiles() = Companion.clearStagedFiles()

    companion object {
        private const val SHARE_DIRECTORY = "reaktor-share"
        private const val STALE_AGE_SECONDS = 24.0 * 60.0 * 60.0

        fun clearStagedFiles() {
            val root = NSTemporaryDirectory() + SHARE_DIRECTORY
            NSFileManager.defaultManager.removeItemAtPath(root, error = null)
        }

        private fun sweepStale(root: String) {
            val manager = NSFileManager.defaultManager
            val cutoff = NSDate().timeIntervalSince1970 - STALE_AGE_SECONDS
            val entries = manager.contentsOfDirectoryAtPath(root, error = null) ?: return
            for (entry in entries) {
                val name = entry as? String ?: continue
                val child = "$root/$name"
                val modified = (manager.attributesOfItemAtPath(child, error = null)?.get(NSFileModificationDate) as? NSDate)?.timeIntervalSince1970
                if (modified != null && modified < cutoff) {
                    manager.removeItemAtPath(child, error = null)
                }
            }
        }
    }

    private fun previewName(payload: SharePayload): String {
        if (payload.fileName.substringAfterLast('/').contains('.')) return payload.fileName
        val extension = UTType.typeWithMIMEType(payload.mimeType)?.preferredFilenameExtension ?: return payload.fileName
        return "${payload.fileName}.$extension"
    }

    /**
     * The controller actually on screen.
     *
     * Presenting from the root while something else is already presented is silently ignored by
     * UIKit, so the chain has to be walked to the end — otherwise the share sheet never appears
     * for a user who opened it from a sheet of the app's own.
     */
    private fun topViewController(): UIViewController? {
        val root = UIApplication.sharedApplication.windows
            .filterIsInstance<UIWindow>()
            .firstOrNull { it.isKeyWindow() }
            ?.rootViewController
            ?: return null

        var top = root
        while (true) top = top.presentedViewController ?: return top
    }

    private fun ByteArray.toNSData(): NSData =
        if (isEmpty()) {
            NSData()
        } else {
            usePinned { pinned -> NSData.create(bytes = pinned.addressOf(0), length = size.toULong()) }
        }
}

private class PreviewItem(private val url: NSURL, private val title: String) : NSObject(), QLPreviewItemProtocol {
    override fun previewItemURL(): NSURL = url

    override fun previewItemTitle(): String = title
}

private class PreviewSource(private val item: PreviewItem) : NSObject(), QLPreviewControllerDataSourceProtocol {
    override fun numberOfPreviewItemsInPreviewController(controller: QLPreviewController): NSInteger = 1

    override fun previewController(controller: QLPreviewController, previewItemAtIndex: NSInteger): QLPreviewItemProtocol = item
}
