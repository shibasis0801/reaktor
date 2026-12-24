package dev.shibasis.reaktor.security

import kotlinx.coroutines.await
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.Promise
import kotlin.time.Clock

private const val IDB_NAME = "reaktor-security-keys"
private const val IDB_VERSION = 1
private const val IDB_STORE = "roots"
private const val WEB_ALGORITHM = "AES-256-GCM"

private val memoryKeys = mutableMapOf<String, dynamic>()

private fun webCrypto(): dynamic {
    val crypto = js("typeof globalThis !== 'undefined' && globalThis.crypto ? globalThis.crypto : null")
    check(crypto != null && crypto.subtle != null && js("typeof crypto.getRandomValues === 'function'") == true) {
        "WebCrypto SubtleCrypto is unavailable in this runtime"
    }
    return crypto
}

internal fun hasWebCrypto(): Boolean =
    js("typeof globalThis !== 'undefined' && !!globalThis.crypto && !!globalThis.crypto.subtle && typeof globalThis.crypto.getRandomValues === 'function'") as Boolean

private fun hasIndexedDb(): Boolean =
    js("typeof indexedDB !== 'undefined' && indexedDB !== null") as Boolean

private fun ByteArray.toUint8Array(): Uint8Array {
    val src = this.unsafeCast<Int8Array>()
    return Uint8Array(src.buffer, src.byteOffset, src.byteLength)
}

private fun ArrayBuffer.toByteArray(): ByteArray {
    val src = Int8Array(this)
    val copy = Int8Array(src.length)
    copy.set(src)
    return copy.unsafeCast<ByteArray>()
}

private suspend fun openKeyDb(): dynamic = suspendCancellableCoroutine { cont ->
    val req = js("indexedDB.open")(IDB_NAME, IDB_VERSION)
    req.onupgradeneeded = { _: dynamic ->
        val db = req.result
        if (!db.objectStoreNames.contains(IDB_STORE)) {
            db.createObjectStore(IDB_STORE)
        }
    }
    req.onsuccess = { _: dynamic ->
        if (cont.isActive) cont.resume(req.result)
    }
    req.onerror = { _: dynamic ->
        if (cont.isActive) cont.resumeWithException(IllegalStateException("IndexedDB open failed: ${req.error?.message}"))
    }
    req.onblocked = { _: dynamic ->
        if (cont.isActive) cont.resumeWithException(IllegalStateException("IndexedDB open blocked"))
    }
}

private suspend fun idbGetKey(namespace: String): dynamic {
    if (!hasIndexedDb()) return memoryKeys[namespace]
    val db = openKeyDb()
    return try {
        suspendCancellableCoroutine { cont ->
            val tx = db.transaction(IDB_STORE, "readonly")
            val req = tx.objectStore(IDB_STORE).get(namespace)
            fun fail(message: String) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException(message))
            }
            req.onsuccess = { _: dynamic -> if (cont.isActive) cont.resume(req.result) }
            req.onerror = { _: dynamic -> fail("IndexedDB get failed: ${req.error?.message}") }
            req.onblocked = { _: dynamic -> fail("IndexedDB get blocked") }
            tx.onerror = { _: dynamic -> fail("IndexedDB get failed: ${tx.error?.message}") }
            tx.onabort = { _: dynamic -> fail("IndexedDB get aborted: ${tx.error?.message}") }
        }
    } finally {
        runCatching { db.close() }
    }
}

private suspend fun idbPutIfAbsent(namespace: String, key: dynamic): dynamic {
    if (!hasIndexedDb()) return memoryKeys.getOrPut(namespace) { key }
    val db = openKeyDb()
    return try {
        suspendCancellableCoroutine { cont ->
            val tx = db.transaction(IDB_STORE, "readwrite")
            val store = tx.objectStore(IDB_STORE)
            val getReq = store.get(namespace)
            var resultKey: dynamic = key
            fun fail(message: String) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException(message))
            }
            getReq.onsuccess = { _: dynamic ->
                val existing = getReq.result
                if (existing != null && existing != undefined) {
                    resultKey = existing
                } else {
                    val putReq = store.put(key, namespace)
                    putReq.onerror = { _: dynamic -> fail("IndexedDB put failed: ${putReq.error?.message}") }
                    putReq.onblocked = { _: dynamic -> fail("IndexedDB put blocked") }
                }
            }
            getReq.onerror = { _: dynamic -> fail("IndexedDB get failed: ${getReq.error?.message}") }
            getReq.onblocked = { _: dynamic -> fail("IndexedDB put blocked") }
            tx.oncomplete = { _: dynamic -> if (cont.isActive) cont.resume(resultKey) }
            tx.onerror = { _: dynamic -> fail("IndexedDB put failed: ${tx.error?.message}") }
            tx.onabort = { _: dynamic -> fail("IndexedDB put aborted: ${tx.error?.message}") }
        }
    } finally {
        runCatching { db.close() }
    }
}

private suspend fun idbDeleteKey(namespace: String) {
    memoryKeys.remove(namespace)
    if (!hasIndexedDb()) return
    val db = openKeyDb()
    try {
        suspendCancellableCoroutine<Unit> { cont ->
            val tx = db.transaction(IDB_STORE, "readwrite")
            val req = tx.objectStore(IDB_STORE).delete(namespace)
            fun fail(message: String) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException(message))
            }
            req.onerror = { _: dynamic -> fail("IndexedDB delete failed: ${req.error?.message}") }
            req.onblocked = { _: dynamic -> fail("IndexedDB delete blocked") }
            tx.oncomplete = { _: dynamic -> if (cont.isActive) cont.resume(Unit) }
            tx.onerror = { _: dynamic -> fail("IndexedDB delete failed: ${tx.error?.message}") }
            tx.onabort = { _: dynamic -> fail("IndexedDB delete aborted: ${tx.error?.message}") }
        }
    } finally {
        runCatching { db.close() }
    }
}

/**
 * Browser [PlatformSecretBox] backed by a non-extractable WebCrypto AES-256-GCM [CryptoKey]
 * persisted via structured cloning in IndexedDB (or an in-memory map on Node test runtimes).
 */
class WebPlatformSecretBox(private val namespace: String) : PlatformSecretBox {
    init {
        require(namespace.isNotBlank() && namespace.length <= 256)
    }

    private val mutex = Mutex()

    private suspend fun getOrCreateKey(): dynamic = mutex.withLock {
        withSecurityProcessLock("key:$namespace") {
            val existing = idbGetKey(namespace)
            if (existing != null && existing != undefined) {
                return@withSecurityProcessLock existing
            }
            val crypto = webCrypto()
            val generated = (crypto.subtle.generateKey(
                js("({ name: 'AES-GCM', length: 256 })"),
                false, // non-extractable: JS cannot export raw key material
                arrayOf("encrypt", "decrypt"),
            ) as Promise<dynamic>).await()
            idbPutIfAbsent(namespace, generated)
        }
    }

    private suspend fun requireExistingKey(): dynamic = mutex.withLock {
        val existing = idbGetKey(namespace)
        if (existing == null || existing == undefined) {
            throw IllegalStateException("The protected root key is unavailable")
        }
        existing
    }

    override suspend fun seal(
        recordType: SecretRecordType,
        recordId: String,
        plaintext: ByteArray,
        aad: ByteArray,
        options: SecretAccessOptions,
    ): SealedSecret {
        require(!options.requireUserPresence) { "This key is configured for background access" }
        val crypto = webCrypto()
        val key = getOrCreateKey()
        val nonce = Uint8Array(12)
        crypto.getRandomValues(nonce)
        val nonceSrc = Int8Array(nonce.buffer, nonce.byteOffset, nonce.byteLength)
        val nonceCopy = Int8Array(nonceSrc.length)
        nonceCopy.set(nonceSrc)
        val nonceBytes = nonceCopy.unsafeCast<ByteArray>()
        val header = SealedSecret(1, WEB_ALGORITHM, namespace, nonceBytes, ByteArray(0), Clock.System.now().toEpochMilliseconds())
        val boundAad = secretAad(recordType, recordId, aad, header)
        val params = js("({})")
        params.name = "AES-GCM"
        params.iv = nonce
        params.additionalData = boundAad.toUint8Array()
        params.tagLength = 128
        val encrypted = (crypto.subtle.encrypt(params, key, plaintext.toUint8Array()) as Promise<ArrayBuffer>).await()
        return header.copy(ciphertext = encrypted.toByteArray())
    }

    override suspend fun open(
        recordType: SecretRecordType,
        recordId: String,
        sealed: SealedSecret,
        aad: ByteArray,
        options: SecretAccessOptions,
    ): ByteArray {
        require(!options.requireUserPresence) { "This key is configured for background access" }
        require(
            sealed.version == 1 &&
                sealed.algorithm == WEB_ALGORITHM &&
                sealed.keyAlias == namespace &&
                sealed.nonce.size == 12 &&
                sealed.ciphertext.size >= 16,
        ) { "Unsupported or malformed sealed secret" }
        val crypto = webCrypto()
        val boundAad = secretAad(recordType, recordId, aad, sealed)
        suspend fun decryptWith(key: dynamic): ByteArray {
            val params = js("({})")
            params.name = "AES-GCM"
            params.iv = sealed.nonce.toUint8Array()
            params.additionalData = boundAad.toUint8Array()
            params.tagLength = 128
            val decrypted =
                (crypto.subtle.decrypt(params, key, sealed.ciphertext.toUint8Array()) as Promise<ArrayBuffer>).await()
            return decrypted.toByteArray()
        }
        return decryptWith(requireExistingKey())
    }

    override suspend fun deleteRoot() = mutex.withLock {
        withSecurityProcessLock("key:$namespace") {
            idbDeleteKey(namespace)
        }
    }
}
