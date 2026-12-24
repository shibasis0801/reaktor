package dev.shibasis.reaktor.cloudflare.storage

import dev.shibasis.reaktor.cloudflare.CloudflareHttpRequest
import dev.shibasis.reaktor.cloudflare.delete
import dev.shibasis.reaktor.cloudflare.put
import dev.shibasis.reaktor.cloudflare.runtime.bindingRead
import dev.shibasis.reaktor.cloudflare.runtime.bindingWrite
import dev.shibasis.reaktor.cloudflare.runtime.promiseOf
import dev.shibasis.reaktor.cloudflare.runtime.readBoundedStream
import dev.shibasis.reaktor.core.cloudflare.R2MultipartOptions
import dev.shibasis.reaktor.core.cloudflare.R2UploadedPart
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.framework.kSerializer
import dev.shibasis.reaktor.core.framework.toByteArray
import dev.shibasis.reaktor.core.framework.toUint8Array
import kotlinx.coroutines.await
import org.khronos.webgl.Uint8Array
import kotlin.js.JsExport
import kotlin.js.Promise
import dev.shibasis.reaktor.core.cloudflare.R2Bucket as RawR2Bucket
import dev.shibasis.reaktor.core.cloudflare.R2MultipartUpload as RawR2MultipartUpload
import dev.shibasis.reaktor.core.cloudflare.R2Object as RawR2Object
import dev.shibasis.reaktor.core.cloudflare.R2ObjectBody as RawR2ObjectBody
import dev.shibasis.reaktor.core.cloudflare.R2Objects as RawR2Objects

@JsExport
class R2Object internal constructor(
    private val raw: RawR2Object,
) {
    val key: String
        get() = raw.key

    val size: Long
        get() = raw.size.toLong()

    val etag: String
        get() = raw.etag

    val contentType: String?
        get() = raw.httpMetadata?.contentType

    val uploadedAt: String
        get() = raw.uploaded.toISOString()

    @JsExport.Ignore
    val customMetadata: Map<String, String>
        get() {
            val metadata = raw.asDynamic().customMetadata ?: return emptyMap()
            val keys = js("Object.keys(metadata)").unsafeCast<Array<String>>()
            return keys.associateWith { key -> metadata[key].toString() }
        }
}

@JsExport
class R2ObjectBody internal constructor(
    private val raw: RawR2ObjectBody,
) {
    val objectInfo: R2Object
        get() = R2Object(raw)

    @JsExport.Ignore
    suspend fun bytes(): ByteArray = raw.arrayBuffer().await().toByteArray()

    /**
     * The object's `ReadableStream`, for serving it onward without buffering.
     *
     * Pair with `CloudflareRouteContext.stream` to hand a large object straight back to the
     * caller; [bytes] is the right choice only when the whole payload is small enough to belong in
     * the isolate.
     */
    val body: dynamic
        get() = raw.asDynamic().body

    @JsExport.Ignore
    suspend fun bytes(maxBytes: Int): ByteArray = readBoundedStream(raw.asDynamic().body, maxBytes)

    @JsExport.Ignore
    suspend fun text(): String = raw.text().await()

    fun textAsync(): Promise<String> = promiseOf { text() }

    fun jsonTextAsync(): Promise<String> = promiseOf {
        text().let { body -> body }
    }

    @JsExport.Ignore
    suspend inline fun <reified T> json(): T =
        dev.shibasis.reaktor.core.framework.json.decodeFromString(text())
}

@JsExport
class R2Bucket internal constructor(
    private val raw: RawR2Bucket,
    private val bindingName: String? = null,
) {
    /**
     * Keys under a prefix.
     *
     * R2 has no way to ask "does this set of objects exist" other than listing, and a caller that
     * stored one logical thing as many objects — a file in chunks, say — needs exactly that to know
     * what it still has to send. Doing it with one `head` per object would be one round trip per
     * chunk before a byte moves.
     *
     * Paged, because R2 caps a listing at 1000 and silently truncating would make "what is missing"
     * answer wrongly on a large object. The cursor is followed here so callers get the whole set.
     */
    @JsExport.Ignore
    suspend fun list(prefix: String, limit: Int = 1000): List<String> {
        val keys = mutableListOf<String>()
        var cursor: String? = null

        do {
            val options = js("({})")
            options.prefix = prefix
            options.limit = limit
            if (cursor != null) options.cursor = cursor

            val page = bindingRead<dynamic>(bindingName, "list") { raw.asDynamic().list(options).unsafeCast<Promise<dynamic>>().await() }
            val objects = page.objects.unsafeCast<Array<dynamic>>()
            objects.forEach { entry -> keys += entry.key.unsafeCast<String>() }

            cursor = if (page.truncated == true) page.cursor.unsafeCast<String?>() else null
        } while (cursor != null)

        return keys
    }

    @JsExport.Ignore
    suspend fun head(key: String): R2Object? = bindingRead(bindingName, "head") { raw.head(key).await()?.let(::R2Object) }

    fun headAsync(key: String): Promise<R2Object?> = promiseOf { head(key) }

    @JsExport.Ignore
    suspend fun get(key: String): R2ObjectBody? = bindingRead(bindingName, "get") { raw.get(key).await()?.let(::R2ObjectBody) }

    fun getAsync(key: String): Promise<R2ObjectBody?> = promiseOf { get(key) }

    @JsExport.Ignore
    suspend fun get(key: String, offset: Long, length: Long?): R2ObjectBody? {
        val range = js("({})")
        range.offset = offset.toDouble()
        if (length != null) range.length = length.toDouble()
        val options = js("({})")
        options.range = range
        return bindingRead(bindingName, "get-range") { raw.asDynamic().get(key, options).unsafeCast<Promise<RawR2ObjectBody?>>().await()?.let(::R2ObjectBody) }
    }


    @JsExport.Ignore
    suspend fun put(key: String, value: ByteArray): R2Object =
        bindingWrite(bindingName, "put") { R2Object(raw.put(key, value.toUint8Array()).await()) }

    /**
     * Stores a `ReadableStream` — a request body, or another R2 object's body — without pulling it
     * through the isolate.
     *
     * The [ByteArray] overloads are right for small payloads and wrong for large ones: a 50 MB
     * upload buffered into Kotlin costs 50 MB of isolate memory to achieve nothing, since the
     * bytes are only ever on their way to R2. Take the stream off
     * [CloudflareHttpRequest.body] and pass it here instead.
     */
    @JsExport.Ignore
    suspend fun putStream(
        key: String,
        stream: dynamic,
        contentType: String? = null,
        metadata: Map<String, String> = emptyMap(),
    ): R2Object =
        bindingWrite(bindingName, "put") {
        R2Object(
            raw.asDynamic()
                .put(key, stream, putOptions(contentType, metadata))
                .unsafeCast<kotlin.js.Promise<RawR2Object>>()
                .await(),
        )
        }

    @JsExport.Ignore
    suspend fun putStreamIfAbsent(
        key: String,
        stream: dynamic,
        contentType: String? = null,
        metadata: Map<String, String> = emptyMap(),
    ): R2Object? = bindingWrite(bindingName, "put-if-absent") {
        val options = putOptions(contentType, metadata) ?: js("({})")
        options.onlyIf = js("new Headers({ 'If-None-Match': '*' })")
        raw.asDynamic().put(key, stream, options)
            .unsafeCast<Promise<RawR2Object?>>()
            .await()?.let(::R2Object)
    }

    @JsExport.Ignore
    suspend fun createMultipartUpload(key: String, contentType: String? = null): R2MultipartUpload =
        bindingWrite(bindingName, "create-multipart-upload") {
            val options = putOptions(contentType).unsafeCast<R2MultipartOptions?>()
            R2MultipartUpload(raw.createMultipartUpload(key, options).await(), bindingName)
        }

    @JsExport.Ignore
    suspend fun put(key: String, value: String): R2Object =
        bindingWrite(bindingName, "put") { R2Object(raw.put(key, value).await()) }

    fun putTextAsync(key: String, value: String): Promise<R2Object> = promiseOf { put(key, value) }

    @JsExport.Ignore
    suspend fun put(
        key: String,
        value: ByteArray,
        contentType: String?,
    ): R2Object =
        bindingWrite(bindingName, "put") {
        R2Object(
            raw.asDynamic()
                .put(key, value.toUint8Array(), putOptions(contentType))
                .unsafeCast<kotlin.js.Promise<RawR2Object>>()
                .await(),
        )
        }

    @JsExport.Ignore
    suspend fun put(
        key: String,
        value: String,
        contentType: String?,
    ): R2Object =
        bindingWrite(bindingName, "put") {
        R2Object(
            raw.asDynamic()
                .put(key, value, putOptions(contentType))
                .unsafeCast<kotlin.js.Promise<RawR2Object>>()
                .await(),
        )
        }

    fun putTextWithContentTypeAsync(
        key: String,
        value: String,
        contentType: String?,
    ): Promise<R2Object> = promiseOf { put(key, value, contentType) }

    @JsExport.Ignore
    suspend fun delete(key: String) {
        bindingWrite(bindingName, "delete") { raw.delete(key).await() }
    }

    fun deleteAsync(key: String): Promise<Unit> = promiseOf { delete(key) }

    @JsExport.Ignore
    suspend fun delete(keys: Collection<String>) {
        if (keys.isEmpty()) return
        keys.chunked(R2MaxDeleteBatch).forEach { batch ->
            bindingWrite(bindingName, "delete-many") { raw.delete(batch.toTypedArray()).await() }
        }
    }

    @JsExport.Ignore
    suspend fun put(
        key: String,
        value: String,
        contentType: String?,
        metadata: Map<String, String>,
    ): R2Object =
        bindingWrite(bindingName, "put") {
            R2Object(
                raw.asDynamic()
                    .put(key, value, putOptions(contentType, metadata))
                    .unsafeCast<kotlin.js.Promise<RawR2Object>>()
                    .await(),
            )
        }

    @JsExport.Ignore
    suspend fun putText(key: String, value: String) {
        put(key, value)
    }

    @JsExport.Ignore
    suspend fun putBytes(key: String, value: ByteArray) {
        put(key, value)
    }

    @JsExport.Ignore
    suspend fun putText(
        key: String,
        value: String,
        contentType: String?,
    ) {
        put(key, value, contentType)
    }

    @JsExport.Ignore
    suspend fun putBytes(
        key: String,
        value: ByteArray,
        contentType: String?,
    ) {
        put(key, value, contentType)
    }

    fun getTextAsync(key: String): Promise<String?> = promiseOf { getText(key) }

    @JsExport.Ignore
    suspend fun getText(key: String): String? = get(key)?.text()

    @JsExport.Ignore
    suspend fun getBytes(key: String): ByteArray? = get(key)?.bytes()

    fun putJsonTextAsync(
        key: String,
        value: String,
        contentType: String? = "application/json",
    ): Promise<Unit> = promiseOf { putText(key, value, contentType) }

    fun getJsonTextAsync(key: String): Promise<String?> = promiseOf { getText(key) }

    @JsExport.Ignore
    suspend inline fun <reified T> putJson(
        key: String,
        value: T,
    ) {
        putText(key, json.encodeToString(kSerializer<T>(), value))
    }

    @JsExport.Ignore
    suspend inline fun <reified T> getJson(key: String): T? =
        getText(key)?.let(dev.shibasis.reaktor.core.framework.json::decodeFromString)

    @JsExport.Ignore
    suspend fun list(prefix: String? = null, limit: Int? = null, cursor: String? = null, delimiter: String? = null, metadata: Boolean = false): R2ListResult {
        val options: dynamic = js("({})")
        if (prefix != null) options.prefix = prefix
        if (limit != null) options.limit = limit
        if (cursor != null) options.cursor = cursor
        if (delimiter != null) options.delimiter = delimiter
        if (metadata) options.include = arrayOf("httpMetadata", "customMetadata")
        val result: RawR2Objects = bindingRead(bindingName, "list") { raw.list(options).await() }
        val objects = result.objects.map { R2Object(it) }
        return R2ListResult(objects, result.truncated, result.cursor, (result.asDynamic().delimitedPrefixes as? Array<String>)?.toList().orEmpty())
    }

    @JsExport.Ignore
    suspend fun listAll(prefix: String): List<R2Object> {
        val all = mutableListOf<R2Object>()
        var cursor: String? = null
        do {
            val options: dynamic = js("({})")
            options.prefix = prefix
            if (cursor != null) options.cursor = cursor
            val result: RawR2Objects = bindingRead(bindingName, "list") { raw.list(options).await() }
            all.addAll(result.objects.map { R2Object(it) })
            cursor = result.cursor
        } while (result.truncated && cursor != null)
        return all
    }
}

class R2MultipartUpload internal constructor(
    private val raw: RawR2MultipartUpload,
    private val bindingName: String?,
) {
    suspend fun uploadPart(number: Int, bytes: Uint8Array): R2UploadedPart =
        bindingWrite(bindingName, "upload-part") { raw.uploadPart(number, bytes).await() }

    suspend fun complete(parts: List<R2UploadedPart>): R2Object =
        bindingWrite(bindingName, "complete-multipart-upload") { R2Object(raw.complete(parts.toTypedArray()).await()) }

    suspend fun abort() {
        bindingWrite(bindingName, "abort-multipart-upload") { raw.abort().await() }
    }
}

class R2ListResult(
    val objects: List<R2Object>,
    val truncated: Boolean,
    val cursor: String?,
    val delimitedPrefixes: List<String> = emptyList(),
)

private fun putOptions(contentType: String?, metadata: Map<String, String> = emptyMap()): dynamic {
    if (contentType == null && metadata.isEmpty()) {
        return undefined
    }

    val options = js("({})")
    if (contentType != null) {
        val httpMetadata = js("({})")
        httpMetadata.contentType = contentType
        options.httpMetadata = httpMetadata
    }
    if (metadata.isNotEmpty()) {
        val custom = js("({})")
        metadata.forEach { (name, value) -> custom[name] = value }
        options.customMetadata = custom
    }
    return options
}

private const val R2MaxDeleteBatch = 1000
