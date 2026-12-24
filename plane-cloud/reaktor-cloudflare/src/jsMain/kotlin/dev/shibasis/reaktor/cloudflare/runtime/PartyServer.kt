package dev.shibasis.reaktor.cloudflare.runtime

import dev.shibasis.reaktor.cloudflare.CloudflareContext
import dev.shibasis.reaktor.cloudflare.CloudflareEnv
import dev.shibasis.reaktor.cloudflare.RawDurableObjectState
import dev.shibasis.reaktor.cloudflare.RawWorkerRequest
import dev.shibasis.reaktor.cloudflare.WorkerExecutionContext
import dev.shibasis.reaktor.cloudflare.cloudflare
import dev.shibasis.reaktor.cloudflare.context
import dev.shibasis.reaktor.cloudflare.storage.CloudflareWorkerRequest
import dev.shibasis.reaktor.cloudflare.storage.DurableObjectState
import dev.shibasis.reaktor.cloudflare.storage.DurableObjectStorage
import dev.shibasis.reaktor.cloudflare.storage.exclusively
import dev.shibasis.reaktor.cloudflare.workerResponse
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.framework.kSerializer
import dev.shibasis.reaktor.core.framework.toByteArray
import dev.shibasis.reaktor.core.framework.toUint8Array
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.promise
import kotlinx.serialization.json.JsonElement
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.ArrayBufferView
import kotlin.js.JsExport
import kotlin.js.JsName
import kotlin.js.Promise

internal external interface RawPartyServerConnection {
    val id: String
    val uri: String?
    val state: dynamic
    fun setState(state: dynamic): dynamic
    fun send(message: dynamic)
    fun close(code: Int = definedExternally, reason: String = definedExternally)
}

internal external interface RawPartyServerConnectionContext {
    val request: RawWorkerRequest
}

internal external interface RawPartyServerInstance {
    val name: String
    val env: dynamic
    val ctx: RawDurableObjectState
    fun broadcast(message: dynamic, without: Array<String> = definedExternally)
    fun getConnection(id: String): RawPartyServerConnection?
    fun getConnections(tag: String = definedExternally): dynamic
}

@JsExport
class PartyServerMessage internal constructor(
    private val raw: dynamic,
) {
    val isText: Boolean
        get() = jsTypeOf(raw) == "string"

    fun textOrNull(): String? =
        if (isText) raw.unsafeCast<String>() else null

    fun requireText(): String = textOrNull() ?: error("PartyServer message is not text")

    @JsExport.Ignore
    fun bytesOrNull(): ByteArray? = when {
        isArrayBuffer(raw) -> raw.unsafeCast<ArrayBuffer>().toByteArray()
        isArrayBufferView(raw) -> raw.unsafeCast<ArrayBufferView>().toByteArray()
        else -> null
    }

    @JsExport.Ignore
    fun requireBytes(): ByteArray = bytesOrNull() ?: error("PartyServer message is not binary")

    @JsExport.Ignore
    fun jsonElementOrNull(): JsonElement? =
        textOrNull()?.let { encoded -> runCatching { json.parseToJsonElement(encoded) }.getOrNull() }

    fun jsonTextOrNull(): String? =
        textOrNull()?.takeIf { encoded -> runCatching { json.parseToJsonElement(encoded) }.isSuccess }

    @JsExport.Ignore
    inline fun <reified T> decodeOrNull(): T? =
        textOrNull()?.let { encoded -> runCatching { json.decodeFromString<T>(encoded) }.getOrNull() }

    @JsExport.Ignore
    fun raw(): Any = raw.unsafeCast<Any>()
}

@JsExport
class PartyServerConnection internal constructor(
    private val raw: RawPartyServerConnection,
) {
    val id: String
        get() = raw.id

    val uri: String?
        get() = raw.uri

    @JsExport.Ignore
    val stateElementOrNull: JsonElement?
        get() {
            val raw0 = raw.state
            return if (raw0 == null) null else dynamicToJsonElement(raw0)
        }

    fun stateJsonTextOrNull(): String? =
        stateElementOrNull?.toJsonText()

    @JsExport.Ignore
    inline fun <reified T> stateOrNull(): T? =
        stateElementOrNull?.let { state -> runCatching { json.decodeFromJsonElement(kSerializer<T>(), state) }.getOrNull() }

    @JsExport.Ignore
    fun clearState(): JsonElement? {
        val raw0 = raw.setState(null)
        return if (raw0 == null) null else dynamicToJsonElement(raw0)
    }

    fun clearStateJsonText(): String? =
        clearState()?.toJsonText()

    @JsExport.Ignore
    fun setState(state: JsonElement?): JsonElement? {
        val raw0 = raw.setState(state?.toDynamic())
        return if (raw0 == null) null else dynamicToJsonElement(raw0)
    }

    fun setStateJsonText(stateJson: String?): String? =
        setState(parseJsonTextOrNull(stateJson))?.toJsonText()

    @JsExport.Ignore
    inline fun <reified T> setState(value: T?): JsonElement? =
        setState(value?.let { json.encodeToJsonElement(kSerializer<T>(), it) })

    val open: Boolean
        get() {
            val state: dynamic = raw.asDynamic().readyState
            return state == undefined || state == SocketOpen
        }

    fun send(message: String) {
        deliver(message)
    }

    @JsExport.Ignore
    fun send(message: ByteArray) {
        deliver(message.toUint8Array())
    }

    @JsExport.Ignore
    fun sendJson(value: JsonElement) {
        deliver(json.encodeToString(JsonElement.serializer(), value))
    }

    @PublishedApi
    @JsExport.Ignore
    internal fun sendEncodedJson(encoded: String) {
        deliver(encoded)
    }

    fun sendJsonText(jsonText: String) {
        deliver(jsonText)
    }

    private fun deliver(message: dynamic) {
        if (!open) return
        try {
            raw.send(message)
        } catch (error: Throwable) {
            if (open) {
                console.error("PartyServer connection send failed:", id, error)
                runCatching { raw.close(1011, "Send failed") }
            }
        }
    }

    @JsExport.Ignore
    inline fun <reified T> sendJson(value: T) {
        sendEncodedJson(json.encodeToString(kSerializer<T>(), value))
    }

    fun close(
        code: Int? = null,
        reason: String? = null,
    ) {
        when {
            code != null && reason != null -> raw.close(code, reason)
            code != null -> raw.close(code)
            else -> raw.close()
        }
    }
}

@JsExport
class PartyServerConnectionContext internal constructor(
    private val raw: RawPartyServerConnectionContext,
) {
    val request: CloudflareWorkerRequest = CloudflareWorkerRequest(raw.request)
}

@JsExport
class PartyServerRoom internal constructor(
    private val raw: RawPartyServerInstance,
) {
    val id: String
        get() = raw.name

    val name: String
        get() = raw.name

    val cloudflare: CloudflareContext
        get() = CloudflareContext(raw.env.unsafeCast<CloudflareEnv>())

    val storage: DurableObjectStorage
        get() = DurableObjectStorage(raw.ctx.storage)

    @JsExport.Ignore
    fun rawRoom(): Any = raw.unsafeCast<Any>()

    @JsExport.Ignore
    fun rawDurableObjectStateOrNull(): DurableObjectState? =
        raw.asDynamic().ctx?.unsafeCast<RawDurableObjectState?>()?.let(::DurableObjectState)

    fun hasRawDurableObjectState(): Boolean = raw.asDynamic().ctx != null

    fun broadcast(message: String) {
        everyone(emptyList()) { it.send(message) }
    }

    @JsExport.Ignore
    fun broadcast(
        message: String,
        without: List<String> = emptyList(),
    ) {
        everyone(without) { it.send(message) }
    }

    fun broadcastWithout(
        message: String,
        without: Array<String>,
    ) {
        everyone(without.toList()) { it.send(message) }
    }

    @JsExport.Ignore
    fun broadcast(
        message: ByteArray,
        without: List<String> = emptyList(),
    ) {
        everyone(without) { it.send(message) }
    }

    private inline fun everyone(without: List<String>, send: (PartyServerConnection) -> Unit) {
        val excluded = if (without.isEmpty()) emptySet() else without.toHashSet()
        connections().forEach { connection ->
            if (connection.id !in excluded) {
                runCatching { send(connection) }.onFailure { error ->
                    console.error("PartyServer broadcast failed:", connection.id, error)
                    runCatching { connection.close(1011, "Broadcast failed") }
                }
            }
        }
    }

    @JsExport.Ignore
    fun broadcastJson(
        value: JsonElement,
        without: List<String> = emptyList(),
    ) {
        broadcast(json.encodeToString(JsonElement.serializer(), value), without)
    }

    @PublishedApi
    @JsExport.Ignore
    internal fun broadcastEncodedJson(
        encoded: String,
        without: List<String>,
    ) {
        broadcast(encoded, without)
    }

    fun broadcastJsonText(
        jsonText: String,
        without: Array<String> = emptyArray(),
    ) {
        everyone(without.toList()) { it.send(jsonText) }
    }

    @JsExport.Ignore
    inline fun <reified T> broadcastJson(
        value: T,
        without: List<String> = emptyList(),
    ) {
        broadcastEncodedJson(json.encodeToString(kSerializer<T>(), value), without)
    }

    fun connectionOrNull(id: String): PartyServerConnection? =
        raw.getConnection(id)?.let(::PartyServerConnection)

    fun connection(id: String): PartyServerConnection =
        connectionOrNull(id) ?: error("Missing PartyServer connection '$id'")

    @JsExport.Ignore
    fun connections(tag: String? = null): List<PartyServerConnection> {
        val iterable = if (tag == null) raw.getConnections() else raw.getConnections(tag)
        return iterableToList(iterable).map { value -> PartyServerConnection(value.unsafeCast<RawPartyServerConnection>()) }
    }

    fun connectionsArray(tag: String? = null): Array<PartyServerConnection> =
        connections(tag).toTypedArray()

    @JsExport.Ignore
    suspend fun <T> blockConcurrencyWhile(block: suspend () -> T): T = raw.ctx.exclusively(block)

    fun blockConcurrencyWhileAsync(block: () -> Promise<Any?>): Promise<Any?> =
        raw.ctx.blockConcurrencyWhile(block)
}

@JsExport
data class PartyServerOptions(
    val hibernate: Boolean = false,
) {
    internal fun toJsObject(): Any {
        val options = js("({})")
        options.hibernate = hibernate
        return options.unsafeCast<Any>()
    }
}

@JsExport
fun partyServerOptions(hibernate: Boolean = false): Any = PartyServerOptions(hibernate).toJsObject()

@JsExport
fun partyServerRequest(value: Any): CloudflareWorkerRequest =
    CloudflareWorkerRequest(value.unsafeCast<RawWorkerRequest>())

@JsExport.Ignore
fun partyServerExecutionContext(value: Any): WorkerExecutionContext =
    value.unsafeCast<WorkerExecutionContext>()

@OptIn(DelicateCoroutinesApi::class)
@JsExport
open class PartyServerDelegate(room: Any) {
    protected val room: PartyServerRoom = PartyServerRoom(room.unsafeCast<RawPartyServerInstance>())

    protected open val serverOptions: PartyServerOptions? = null

    protected open val callbackContext: kotlin.coroutines.CoroutineContext get() = kotlin.coroutines.EmptyCoroutineContext

    @JsName("options")
    val options: Any?
        get() = serverOptions?.toJsObject()

    protected open suspend fun handleConnectionTags(
        connection: PartyServerConnection,
        context: PartyServerConnectionContext,
    ): Array<String> = emptyArray()

    protected open suspend fun handleStart(props: Any?) {
    }

    protected open suspend fun handleConnect(
        connection: PartyServerConnection,
        context: PartyServerConnectionContext,
    ) {
    }

    protected open suspend fun handleMessage(
        message: PartyServerMessage,
        sender: PartyServerConnection,
    ) {
    }

    protected open suspend fun handleConnectionClose(
        connection: PartyServerConnection,
        code: Int,
        reason: String,
        wasClean: Boolean,
    ) {
        handleClose(connection)
    }

    protected open suspend fun handleClose(connection: PartyServerConnection) {
    }

    protected open suspend fun handleError(
        connection: PartyServerConnection,
        error: Throwable,
    ) {
    }

    protected open suspend fun handleRequest(request: CloudflareWorkerRequest): Any =
        workerResponse(
            body = "Not found",
            status = 404,
            headers = mapOf("Content-Type" to "text/plain; charset=utf-8"),
        )

    protected open suspend fun handleAlarm() {
    }

    @JsName("getConnectionTags")
    fun getConnectionTags(connectionValue: Any, contextValue: Any): dynamic = dev.shibasis.reaktor.cloudflare.workerPromise(callbackContext) {
        handleConnectionTags(connection(connectionValue), context(contextValue))
    }

    @JsName("onStart")
    fun onStart(props: Any? = null): dynamic = dev.shibasis.reaktor.cloudflare.workerPromise(callbackContext) {
        handleStart(props)
    }

    @JsName("onConnect")
    fun onConnect(connectionValue: Any, contextValue: Any): dynamic = dev.shibasis.reaktor.cloudflare.workerPromise(callbackContext) {
        handleConnect(connection(connectionValue), context(contextValue))
    }

    @JsName("onMessage")
    fun onMessage(connectionValue: Any, messageValue: Any): dynamic = dev.shibasis.reaktor.cloudflare.workerPromise(callbackContext) {
        handleMessage(PartyServerMessage(messageValue), connection(connectionValue))
    }

    @JsName("onClose")
    fun onClose(
        connectionValue: Any,
        code: Int = 0,
        reason: String = "",
        wasClean: Boolean = false,
    ): dynamic = dev.shibasis.reaktor.cloudflare.workerPromise(callbackContext) {
        handleConnectionClose(connection(connectionValue), code, reason, wasClean)
    }

    @JsName("onError")
    fun onError(connectionValue: Any, errorValue: Any): dynamic = dev.shibasis.reaktor.cloudflare.workerPromise(callbackContext) {
        handleError(connection(connectionValue), errorValue.asThrowable())
    }

    @JsName("onRequest")
    fun onRequest(requestValue: Any): dynamic = dev.shibasis.reaktor.cloudflare.workerPromise(callbackContext) {
        handleRequest(request(requestValue))
    }

    @JsName("onAlarm")
    fun onAlarm(): dynamic = dev.shibasis.reaktor.cloudflare.workerPromise(callbackContext) {
        handleAlarm()
    }

    protected fun connection(value: Any): PartyServerConnection =
        PartyServerConnection(value.unsafeCast<RawPartyServerConnection>())

    protected fun context(value: Any): PartyServerConnectionContext =
        PartyServerConnectionContext(value.unsafeCast<RawPartyServerConnectionContext>())

    protected fun request(value: Any): CloudflareWorkerRequest =
        CloudflareWorkerRequest(value.unsafeCast<RawWorkerRequest>())

    protected fun unauthorized(message: String = "Unauthorized"): Any =
        workerResponse(
            body = message,
            status = 401,
            headers = mapOf("Content-Type" to "text/plain; charset=utf-8"),
        )
}

private fun Any?.asThrowable(): Throwable = when (this) {
    is Throwable -> this
    null -> IllegalStateException("Unknown PartyServer error")
    else -> IllegalStateException(this.toString())
}

private fun isArrayBuffer(value: dynamic): Boolean =
    js("typeof ArrayBuffer !== 'undefined' && value instanceof ArrayBuffer") as Boolean

private fun isArrayBufferView(value: dynamic): Boolean =
    js("typeof ArrayBuffer !== 'undefined' && ArrayBuffer.isView(value)") as Boolean

private fun iterableToList(iterable: dynamic): List<dynamic> =
    js("Array.from(iterable)").unsafeCast<Array<dynamic>>().toList()

private const val SocketOpen = 1
