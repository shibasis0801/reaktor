package dev.shibasis.reaktor.cloud.http

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.TimeUnit
import dev.shibasis.reaktor.cloud.InfrastructureSession

class BoundedHttp(private val session: InfrastructureSession) {
    private val client = session.own(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER).build())

    fun request(uri: URI, body: String? = null, headers: Map<String, String> = emptyMap(), maxBytes: Int = 8_388_608): String {
        return response(uri, body, headers, maxBytes).body
    }

    fun response(uri: URI, body: String? = null, headers: Map<String, String> = emptyMap(), maxBytes: Int = 8_388_608): BoundedHttpResponse {
        require(uri.scheme in setOf("http", "https") && uri.userInfo == null && uri.fragment == null)
        require(maxBytes in 1..8_388_608)
        val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
        headers.forEach { (key, value) -> builder.safeHeader(key, value) }
        if (body == null) builder.GET() else builder.POST(HttpRequest.BodyPublishers.ofString(body))
        val request = builder.build()
        var attempt = 1
        while (true) {
            val pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
            session.own(AutoCloseable { pending.cancel(true) })
            val response = pending.get(25, TimeUnit.SECONDS)
            val stream = session.own(response.body())
            val wait = Retry.waitMillis(response, attempt)
            if (wait == null) return stream.use {
                val bytes = it.readNBytes(maxBytes + 1)
                check(bytes.size <= maxBytes) { "Remote response exceeds the configured limit" }
                if (response.statusCode() !in 200..299) throw ProviderHttpFailure(response.statusCode(), bytes.toString(Charsets.UTF_8))
                BoundedHttpResponse(bytes.toString(Charsets.UTF_8), response.headers().map())
            }
            stream.close()
            Thread.sleep(wait)
            attempt++
        }
    }
}

class BoundedHttpResponse(val body: String, val headers: Map<String, List<String>>) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    override fun toString() = "BoundedHttpResponse(body and headers redacted)"
}

class ProviderHttpFailure(val status: Int, val privateBody: String) : IllegalStateException("Remote provider returned HTTP $status")
