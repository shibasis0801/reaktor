@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.shibasis.reaktor.notification

import dev.shibasis.reaktor.security.PlatformSecurity
import platform.Foundation.NSDataWritingAtomic
import platform.Foundation.NSDataWritingFileProtectionCompleteUntilFirstUserAuthentication
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToURL

fun DarwinSealedNoticePreviews(namespace: String, appGroup: String, keychainGroup: String): SealedNoticePreviews? {
    require(namespace.matches(Regex("[a-zA-Z0-9_.-]{1,128}")))
    val manager = NSFileManager.defaultManager
    val container = manager.containerURLForSecurityApplicationGroupIdentifier(appGroup)?.path ?: return null
    val path = "$container/$namespace.previews"
    val url = NSURL.fileURLWithPath(path)
    return SealedNoticePreviews(
        PlatformSecurity.secretBox(namespace, keychainGroup),
        read = {
            NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)
        },
        write = { value ->
            if (value == null) {
                manager.removeItemAtPath(path, null)
            } else {
                val data = checkNotNull(NSString.create(string = value).dataUsingEncoding(NSUTF8StringEncoding))
                val options = NSDataWritingAtomic or NSDataWritingFileProtectionCompleteUntilFirstUserAuthentication
                check(data.writeToURL(url, options = options, error = null))
                url.setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
            }
        },
    )
}
