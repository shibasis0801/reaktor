@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.secrets

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateWithCString
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanFalse
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFStringEncodingUTF8
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecAttrSynchronizable
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData

/**
 * Multi-key iOS/macOS Keychain vault using Security.framework generic password items.
 */
class DarwinKeychainVault(private val service: String) : DeviceVault {
    override val backendName: String = "Apple Keychain"

    override suspend fun read(key: String): ByteArray? = withContext(Dispatchers.Default) {
        readRaw(key)
    }

    override suspend fun write(key: String, value: ByteArray): Unit = withContext(Dispatchers.Default) {
        require(key.isNotBlank() && key != INDEX_KEY) { "Invalid Keychain key." }
        writeRaw(key, value)
        val updated = readIndex() + key
        writeRaw(INDEX_KEY, updated.sorted().joinToString("\n").encodeToByteArray())
    }

    override suspend fun delete(key: String): Unit = withContext(Dispatchers.Default) {
        deleteRaw(key)
        val remaining = readIndex() - key
        if (remaining.isEmpty()) {
            deleteRaw(INDEX_KEY)
        } else {
            writeRaw(INDEX_KEY, remaining.sorted().joinToString("\n").encodeToByteArray())
        }
    }

    override suspend fun keys(): Set<String> = withContext(Dispatchers.Default) {
        readIndex()
    }

    private fun readIndex(): Set<String> =
        readRaw(INDEX_KEY)?.decodeToString()?.lineSequence()?.filter(String::isNotBlank)?.toSet().orEmpty()

    private fun readRaw(account: String): ByteArray? = withQuery(account) { query ->
        memScoped {
            CFDictionarySetValue(query, kSecReturnData, kCFBooleanTrue)
            CFDictionarySetValue(query, kSecMatchLimit, kSecMatchLimitOne)
            val result = alloc<CFTypeRefVar>()
            result.value = null
            val status = SecItemCopyMatching(query, result.ptr)
            if (status == errSecItemNotFound) return@memScoped null
            check(status == errSecSuccess) { "Keychain read failed ($status)." }
            val data = requireNotNull(result.value) as CFDataRef
            try {
                val size = CFDataGetLength(data).toInt()
                if (size == 0) ByteArray(0) else requireNotNull(CFDataGetBytePtr(data)).readBytes(size)
            } finally {
                CFRelease(data)
            }
        }
    }

    private fun writeRaw(account: String, value: ByteArray) {
        val bytes = if (value.isEmpty()) ByteArray(1) else value
        bytes.usePinned { pinned ->
            val data = requireNotNull(CFDataCreate(null, pinned.addressOf(0).reinterpret(), value.size.toLong()))
            val attributes = mutableDictionary()
            try {
                CFDictionarySetValue(attributes, kSecValueData, data)
                CFDictionarySetValue(attributes, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                withQuery(account) { query ->
                    val updated = SecItemUpdate(query, attributes)
                    val status = if (updated == errSecItemNotFound) {
                        CFDictionarySetValue(query, kSecValueData, data)
                        CFDictionarySetValue(
                            query,
                            kSecAttrAccessible,
                            kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
                        )
                        SecItemAdd(query, null)
                    } else {
                        updated
                    }
                    check(status == errSecSuccess) { "Keychain write failed ($status)." }
                }
            } finally {
                CFRelease(attributes)
                CFRelease(data)
            }
        }
    }

    private fun deleteRaw(account: String) = withQuery(account) { query ->
        val status = SecItemDelete(query)
        check(status == errSecSuccess || status == errSecItemNotFound) { "Keychain delete failed ($status)." }
    }

    private fun <T> withQuery(account: String, block: (CFMutableDictionaryRef) -> T): T {
        val query = mutableDictionary()
        val serviceRef = requireNotNull(CFStringCreateWithCString(null, service, kCFStringEncodingUTF8))
        val accountRef = requireNotNull(CFStringCreateWithCString(null, account, kCFStringEncodingUTF8))
        return try {
            CFDictionarySetValue(query, kSecClass, kSecClassGenericPassword)
            CFDictionarySetValue(query, kSecAttrService, serviceRef)
            CFDictionarySetValue(query, kSecAttrAccount, accountRef)
            CFDictionarySetValue(query, kSecAttrSynchronizable, kCFBooleanFalse)
            block(query)
        } finally {
            CFRelease(query)
            CFRelease(accountRef)
            CFRelease(serviceRef)
        }
    }

    private fun mutableDictionary(): CFMutableDictionaryRef = requireNotNull(
        CFDictionaryCreateMutable(
            null,
            0,
            kCFTypeDictionaryKeyCallBacks.ptr,
            kCFTypeDictionaryValueCallBacks.ptr,
        ),
    )

    private companion object {
        const val INDEX_KEY = "__vault_index__"
    }
}
