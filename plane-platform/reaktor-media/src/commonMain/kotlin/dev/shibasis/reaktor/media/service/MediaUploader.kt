package dev.shibasis.reaktor.media.service

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.io.network.http
import dev.shibasis.reaktor.media.gallery.GalleryAdapter
import dev.shibasis.reaktor.media.gallery.MediaPick
import io.ktor.client.HttpClient
import io.ktor.client.plugins.onUpload
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.Serializable

@Serializable
private data class UploadEnvelope(val message: String? = null, val link: String? = null, val error: String? = null)

class MediaUploader(
    baseUrl: String,
    private val httpClient: HttpClient = http,
    /**
     * Auth (and any other) headers for the upload. Media endpoints are typically authenticated,
     * and an unauthenticated POST fails with 401 rather than storing anything.
     */
    private val headers: suspend () -> Map<String, String> = { emptyMap() },
    private val onUnauthorized: (suspend () -> Boolean)? = null,
) {
    private val baseUrl: String = baseUrl.trimEnd('/')

    suspend fun upload(
        path: String,
        bytes: ByteArray,
        contentType: String,
        @Suppress("UNUSED_PARAMETER") fileName: String = path.substringAfterLast('/'),
        progress: (suspend (sent: Long, total: Long?) -> Unit)? = null,
    ): Result<String> = runCatchingCancellable {
        val url = "$baseUrl/${path.trimStart('/')}"
        val parsedType = runCatchingCancellable { ContentType.parse(contentType) }.getOrNull()
            ?: ContentType.Application.OctetStream
        var response = executeUpload(url, parsedType, bytes, progress)
        if (response.status == HttpStatusCode.Unauthorized && onUnauthorized?.invoke() == true) {
            response = executeUpload(url, parsedType, bytes, progress)
        }
        val body = response.bodyAsText()
        val envelope = runCatchingCancellable {
            json.decodeFromString(UploadEnvelope.serializer(), body)
        }.getOrNull()
        envelope?.link
            ?: error(envelope?.error ?: "Upload failed (status=${response.status.value}): $body")
    }

    private suspend fun executeUpload(
        url: String,
        parsedType: ContentType,
        bytes: ByteArray,
        progress: (suspend (sent: Long, total: Long?) -> Unit)?,
    ): HttpResponse {
        val uploadHeaders = headers()
        return httpClient.post(url) {
            timeout {
                connectTimeoutMillis = ConnectTimeoutMillis
                socketTimeoutMillis = SocketTimeoutMillis
                requestTimeoutMillis = requestTimeoutMillisFor(bytes.size)
            }
            contentType(parsedType)
            uploadHeaders.forEach { (name, value) -> header(name, value) }
            progress?.let { listener -> onUpload { sent, total -> listener(sent, total) } }
            setBody(bytes)
        }
    }

    private fun requestTimeoutMillisFor(sizeBytes: Int): Long {
        val scaled = BaseRequestTimeoutMillis + (sizeBytes.toLong() / BytesPerSecondAllowance) * 1_000L
        return scaled.coerceIn(MinRequestTimeoutMillis, MaxRequestTimeoutMillis)
    }

    private companion object {
        const val ConnectTimeoutMillis = 15_000L
        const val SocketTimeoutMillis = 60_000L
        const val BaseRequestTimeoutMillis = 60_000L
        const val MinRequestTimeoutMillis = 120_000L
        const val MaxRequestTimeoutMillis = 600_000L
        const val BytesPerSecondAllowance = 16_384L
    }
}

suspend fun GalleryAdapter<*>.pickAndUpload(
    uploader: MediaUploader,
    pathBuilder: (MediaPick) -> String,
): Result<String>? {
    val pick = pickImage() ?: return null
    return uploader.upload(
        path = pathBuilder(pick),
        bytes = pick.bytes,
        contentType = pick.mimeType,
        fileName = pick.suggestedName ?: pathBuilder(pick).substringAfterLast('/'),
    )
}
