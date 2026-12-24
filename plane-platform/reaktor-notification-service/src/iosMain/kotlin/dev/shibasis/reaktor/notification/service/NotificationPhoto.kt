@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.notification.service

import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreCrypto.CC_SHA256_CTX
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA256_Final
import platform.CoreCrypto.CC_SHA256_Init
import platform.CoreCrypto.CC_SHA256_Update
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFNumberCreate
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFBooleanFalse
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFNumberIntType
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSData
import platform.Foundation.NSDataWritingAtomic
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDomainMask
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.dataWithContentsOfURL
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToURL
import platform.ImageIO.CGImageSourceCreateThumbnailAtIndex
import platform.ImageIO.CGImageSourceCreateWithData
import platform.ImageIO.kCGImageSourceCreateThumbnailFromImageAlways
import platform.ImageIO.kCGImageSourceCreateThumbnailWithTransform
import platform.ImageIO.kCGImageSourceShouldCache
import platform.ImageIO.kCGImageSourceShouldCacheImmediately
import platform.ImageIO.kCGImageSourceThumbnailMaxPixelSize
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIImagePNGRepresentation
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationAttachment
import platform.UserNotifications.UNNotificationContent

internal data class NotificationPhoto(val data: NSData, val extension: String) {
    companion object {
        private const val MaxResponseBytes = 512 * 1024L
        private const val TimeoutSeconds = 3.0
        private const val AvatarPixels = 192
        private const val JpegQuality = 0.85
        private const val MaxCachedFiles = 32
        private const val CacheDirectoryName = "reaktor-notification-photos"
        private const val HexDigits = "0123456789abcdef"
        private val SupportedMimeTypes = setOf(
            "image/jpeg",
            "image/jpg",
            "image/png",
            "image/webp",
            "image/heic",
            "image/heif",
        )

        private val session: NSURLSession by lazy {
            val configuration = NSURLSessionConfiguration.ephemeralSessionConfiguration().apply {
                timeoutIntervalForRequest = TimeoutSeconds
                timeoutIntervalForResource = TimeoutSeconds
                requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
                URLCache = null
            }
            NSURLSession.sessionWithConfiguration(configuration)
        }

        fun load(address: String?, complete: (NotificationPhoto?) -> Unit) {
            val url = address?.takeIf { it.startsWith("https://") }?.let(NSURL::URLWithString)
            if (url == null) {
                complete(null)
                return
            }
            readCached(address)?.let { cached ->
                complete(cached)
                return
            }
            val request = NSMutableURLRequest.requestWithURL(url).apply { setTimeoutInterval(TimeoutSeconds) }
            session.dataTaskWithRequest(request) { data, response, _ ->
                val photo = decodeResponse(data, response as? NSHTTPURLResponse)
                if (photo != null) writeCached(address, photo)
                complete(photo)
            }.resume()
        }

        fun attach(photo: NotificationPhoto?, content: UNNotificationContent): UNNotificationContent {
            if (photo == null) return content
            val mutable = content.mutableCopy() as? UNMutableNotificationContent ?: return content
            val directory = NSURL.fileURLWithPath(NSTemporaryDirectory(), isDirectory = true)
            val file = directory
                .URLByAppendingPathComponent(NSUUID().UUIDString)
                ?.URLByAppendingPathExtension(photo.extension)
                ?: return content
            if (!photo.data.writeToURL(file, atomically = true)) return content
            val attachment = UNNotificationAttachment.attachmentWithIdentifier("sender", file, null, null)
                ?: return content
            mutable.setAttachments(listOf(attachment))
            return mutable
        }

        private fun decodeResponse(data: NSData?, response: NSHTTPURLResponse?): NotificationPhoto? {
            if (data == null || response == null || response.statusCode != 200L) return null
            if (response.expectedContentLength > MaxResponseBytes) return null
            if (data.length == 0uL || data.length > MaxResponseBytes.toULong()) return null
            val mime = response.MIMEType?.lowercase()?.substringBefore(';')?.trim()
            if (mime != null && mime !in SupportedMimeTypes) return null
            return downsample(data, preservePng = mime == "image/png")
        }

        private fun downsample(raw: NSData, preservePng: Boolean): NotificationPhoto? = memScoped {
            val cfData = CFBridgingRetain(raw) as? CFDataRef ?: return null
            val source = CGImageSourceCreateWithData(cfData, null)
            CFRelease(cfData)
            if (source == null) return null
            val options = CFDictionaryCreateMutable(
                null,
                5,
                kCFTypeDictionaryKeyCallBacks.ptr,
                kCFTypeDictionaryValueCallBacks.ptr,
            )
            val maxPixels = alloc<IntVar>().apply { value = AvatarPixels }
            val maxPixelNumber = CFNumberCreate(null, kCFNumberIntType, maxPixels.ptr)
            try {
                if (options == null || maxPixelNumber == null) return null
                CFDictionarySetValue(options, kCGImageSourceCreateThumbnailFromImageAlways, kCFBooleanTrue)
                CFDictionarySetValue(options, kCGImageSourceCreateThumbnailWithTransform, kCFBooleanTrue)
                CFDictionarySetValue(options, kCGImageSourceShouldCache, kCFBooleanFalse)
                CFDictionarySetValue(options, kCGImageSourceShouldCacheImmediately, kCFBooleanFalse)
                CFDictionarySetValue(options, kCGImageSourceThumbnailMaxPixelSize, maxPixelNumber)
                val cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0u, options) ?: return null
                encodeThumbnail(cgImage, preservePng)
            } finally {
                if (maxPixelNumber != null) CFRelease(maxPixelNumber)
                if (options != null) CFRelease(options)
                CFRelease(source)
            }
        }

        private fun encodeThumbnail(cgImage: CGImageRef, preservePng: Boolean): NotificationPhoto? =
            try {
                val image = UIImage.imageWithCGImage(cgImage)
                val encoded = if (preservePng) {
                    UIImagePNGRepresentation(image)
                } else {
                    UIImageJPEGRepresentation(image, JpegQuality)
                }
                encoded?.let { NotificationPhoto(it, if (preservePng) "png" else "jpg") }
            } finally {
                CGImageRelease(cgImage)
            }

        private fun cacheDirectory(): NSURL? {
            val manager = NSFileManager.defaultManager
            val base = manager.URLForDirectory(
                NSCachesDirectory,
                NSUserDomainMask,
                appropriateForURL = null,
                create = true,
                error = null,
            ) ?: NSURL.fileURLWithPath(NSTemporaryDirectory(), isDirectory = true)
            val directory = base.URLByAppendingPathComponent(CacheDirectoryName, isDirectory = true) ?: return null
            manager.createDirectoryAtURL(directory, withIntermediateDirectories = true, attributes = null, error = null)
            return directory
        }

        private fun readCached(address: String): NotificationPhoto? {
            val directory = cacheDirectory() ?: return null
            val key = cacheKey(address)
            for (extension in listOf("jpg", "png")) {
                val file = directory.URLByAppendingPathComponent("$key.$extension") ?: continue
                val data = NSData.dataWithContentsOfURL(file)
                if (data != null && data.length > 0uL && data.length <= MaxResponseBytes.toULong()) {
                    return NotificationPhoto(data, extension)
                }
            }
            return null
        }

        private fun writeCached(address: String, photo: NotificationPhoto) {
            val directory = cacheDirectory() ?: return
            val file = directory.URLByAppendingPathComponent("${cacheKey(address)}.${photo.extension}") ?: return
            photo.data.writeToURL(file, options = NSDataWritingAtomic, error = null)
            pruneCache(directory)
        }

        private fun pruneCache(directory: NSURL) {
            val manager = NSFileManager.defaultManager
            val entries = manager.contentsOfDirectoryAtURL(
                directory,
                includingPropertiesForKeys = null,
                options = 0u,
                error = null,
            ).orEmpty().filterIsInstance<NSURL>()
            if (entries.size <= MaxCachedFiles) return
            entries
                .sortedBy { url ->
                    val path = url.path ?: return@sortedBy 0.0
                    val attributes = manager.attributesOfItemAtPath(path, error = null)
                    (attributes?.get(NSFileModificationDate) as? NSDate)?.timeIntervalSince1970 ?: 0.0
                }
                .take(entries.size - MaxCachedFiles)
                .forEach { manager.removeItemAtURL(it, error = null) }
        }

        private fun cacheKey(address: String): String = memScoped {
            val bytes = address.encodeToByteArray()
            val context = alloc<CC_SHA256_CTX>()
            val digest = allocArray<UByteVar>(CC_SHA256_DIGEST_LENGTH)
            CC_SHA256_Init(context.ptr)
            if (bytes.isNotEmpty()) {
                bytes.usePinned { pinned ->
                    CC_SHA256_Update(context.ptr, pinned.addressOf(0), bytes.size.toUInt())
                }
            }
            CC_SHA256_Final(digest, context.ptr)
            buildString(CC_SHA256_DIGEST_LENGTH * 2) {
                for (index in 0 until CC_SHA256_DIGEST_LENGTH) {
                    val value = digest[index].toInt() and 0xFF
                    append(HexDigits[value ushr 4])
                    append(HexDigits[value and 0x0F])
                }
            }
        }
    }
}
