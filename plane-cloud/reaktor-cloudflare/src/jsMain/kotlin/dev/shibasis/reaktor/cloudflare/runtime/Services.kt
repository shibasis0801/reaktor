package dev.shibasis.reaktor.cloudflare.runtime

import dev.shibasis.reaktor.cloudflare.RawServiceBinding
import dev.shibasis.reaktor.cloudflare.decode
import dev.shibasis.reaktor.cloudflare.storage.CloudflareResponse
import dev.shibasis.reaktor.cloudflare.storage.requestInit
import kotlinx.coroutines.await
import kotlinx.serialization.json.JsonElement
import kotlin.js.JsExport
import kotlin.js.Promise
import kotlin.js.jsTypeOf

@JsExport
class WorkerService internal constructor(
    private val raw: RawServiceBinding,
    private val bindingName: String? = null,
) {
    fun hasRpc(method: String): Boolean = jsTypeOf(raw.asDynamic()[method]) == "function"

    @JsExport.Ignore
    suspend fun rpc(method: String, vararg args: Any?): dynamic =
        bindingWrite(bindingName, "rpc.$method") {
            val target = raw.asDynamic()
            check(jsTypeOf(target[method]) == "function") { "Missing RPC method '$method' on binding '${bindingName ?: "service"}'" }
            val result = invokeRpcMethod(target, method, args)
            asPromise(result).await()
        }
    @JsExport.Ignore
    suspend fun fetch(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): CloudflareResponse =
        if (method == "GET" || method == "HEAD") bindingRead(bindingName, "fetch") {
            CloudflareResponse(raw.fetch(url, requestInit(method, body, headers)).await())
        } else bindingWrite(bindingName, "fetch") {
            CloudflareResponse(raw.fetch(url, requestInit(method, body, headers)).await())
        }

    fun fetchAsync(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Any? = null,
    ): Promise<CloudflareResponse> = promiseOf {
        fetch(url, method, body, anyToStringMap(headers))
    }

    @JsExport.Ignore
    suspend fun text(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): String = fetch(url, method, body, headers).text()

    fun textAsync(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Any? = null,
    ): Promise<String> = promiseOf {
        text(url, method, body, anyToStringMap(headers))
    }

    @JsExport.Ignore
    suspend fun jsonElement(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): JsonElement = fetch(url, method, body, headers).jsonElement()

    fun jsonTextAsync(
        url: String,
        method: String = "GET",
        body: String? = null,
        headers: Any? = null,
    ): Promise<String> = promiseOf {
        jsonElement(url, method, body, anyToStringMap(headers)).toJsonText()
    }

    @JsExport.Ignore
    suspend inline fun <reified T> getJson(url: String): T =
        fetch(url = url).decode()
}

private fun invokeRpcMethod(target: dynamic, method: String, args: Array<out Any?>): dynamic =
    js("target[method](...args)")

private fun asPromise(value: dynamic): Promise<dynamic> =
    js("Promise.resolve(value)")
