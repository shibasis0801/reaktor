package dev.shibasis.reaktor.cloudflare

import dev.shibasis.reaktor.cloudflare.runtime.RawWorkersAI
import dev.shibasis.reaktor.cloudflare.runtime.WorkerService
import dev.shibasis.reaktor.cloudflare.runtime.WorkersAI
import dev.shibasis.reaktor.cloudflare.security.RateLimiter
import dev.shibasis.reaktor.cloudflare.security.RawRateLimiter
import dev.shibasis.reaktor.cloudflare.storage.DurableObjectNamespace
import dev.shibasis.reaktor.cloudflare.storage.R2Bucket
import dev.shibasis.reaktor.cloudflare.storage.VectorIndex
import org.khronos.webgl.ArrayBuffer
import kotlin.js.JsExport
import kotlin.js.Promise
import dev.shibasis.reaktor.core.cloudflare.R2Bucket as RawR2Bucket

external interface CloudflareEnv

internal external interface RawHyperdrive {
    val connectionString: String
}

internal external interface RawServiceBinding {
    fun fetch(input: dynamic, init: dynamic = definedExternally): Promise<RawWorkerResponse>
}

internal external interface RawHeaders {
    fun get(name: String): String?
}

external interface WorkerExecutionContext {
    fun waitUntil(promise: Promise<Any?>)
    fun passThroughOnException()
}

internal external interface RawWorkerResponse {
    val ok: Boolean
    val status: Number
    fun text(): Promise<String>
    fun json(): Promise<dynamic>
}

internal external interface RawWorkerRequest {
    val method: String?
    val url: String
    val headers: RawHeaders
    fun text(): Promise<String>
    fun arrayBuffer(): Promise<ArrayBuffer>
    fun formData(): Promise<RawFormData>
}

internal external interface RawFormData {
    fun get(name: String): dynamic
}

internal external interface RawFile {
    val name: String
    val type: String
    fun arrayBuffer(): Promise<ArrayBuffer>
    fun text(): Promise<String>
}

external interface HonoRequest {
    val raw: dynamic
    fun text(): Promise<String>
    fun query(): dynamic
    fun queries(): dynamic
    fun param(): dynamic
    fun header(): dynamic
}

external interface HonoContext {
    val req: HonoRequest
    val env: CloudflareEnv
    val executionCtx: WorkerExecutionContext
}

/**
 * The `hono` module itself.
 *
 * Bound as an external object rather than as `@JsModule @JsName("Hono") external val`, because that
 * form emits `import Hono from "hono"` — a *default* import — and hono has only named exports. The
 * bundler rejects it outright once anything actually references it. An external object maps to the
 * module's namespace, so [Hono] below reads a named export the way the package provides it.
 */
@JsModule("hono")
external object HonoModule {
    @JsName("Hono")
    val HonoFactory: dynamic
}

@JsModule("hono/cors")
external object HonoCorsModule {
    fun cors(options: dynamic): dynamic
}

external interface Hono {
    fun on(method: String, path: String, handler: (HonoContext) -> dynamic): Hono
    fun all(path: String, handler: (HonoContext) -> dynamic): Hono
    fun use(path: String, middleware: dynamic): Hono
    fun route(path: String, app: Hono): Hono
    fun fetch(request: dynamic, env: CloudflareEnv = definedExternally, executionCtx: WorkerExecutionContext = definedExternally): dynamic
}

/**
 * A Hono app.
 *
 * The indirection through [newInstance] is load-bearing. `js("new HonoFactory()")` is a string the
 * Kotlin compiler does not read, so the *only* reference to the module used to be invisible to it —
 * the import was eliminated as unused, and the emitted code then called a `HonoFactory` that did
 * not exist. It failed at the first request with `ReferenceError: HonoFactory is not defined`,
 * having compiled and bundled without complaint.
 *
 * Reading it into a Kotlin local first is a real reference, so the import survives; the `js()` call
 * then constructs a value that was passed to it as a parameter rather than naming a module binding.
 */
fun Hono(): Hono {
    val factory = HonoModule.HonoFactory
    return newInstance(factory)
}

private fun newInstance(ctor: dynamic): Hono = js("new ctor()")

internal external interface RawD1Result {
    val success: Boolean?
    val results: Array<dynamic>?
    val meta: dynamic
}

internal external interface RawD1PreparedStatement {
    fun bind(vararg values: Any?): RawD1PreparedStatement
    fun first(columnName: String = definedExternally): Promise<Any?>
    fun run(): Promise<RawD1Result>
    fun all(): Promise<RawD1Result>
}

internal external interface RawD1Database {
    fun prepare(query: String): RawD1PreparedStatement
    fun batch(statements: Array<RawD1PreparedStatement>): Promise<Array<RawD1Result>>
}

internal external interface RawDurableObjectId {
    override fun toString(): String
}

internal external interface RawDurableObjectGetOptions {
    var locationHint: String?
}

internal external interface RawDurableObjectNamespace {
    fun newUniqueId(options: dynamic = definedExternally): RawDurableObjectId
    fun idFromName(name: String): RawDurableObjectId
    fun idFromString(id: String): RawDurableObjectId
    fun get(id: RawDurableObjectId, options: RawDurableObjectGetOptions = definedExternally): RawDurableObjectStub
    fun getByName(name: String): RawDurableObjectStub
}

internal external interface RawDurableObjectStub {
    fun fetch(input: dynamic, init: dynamic = definedExternally): Promise<RawWorkerResponse>
}

internal external interface RawDurableObjectStorage {
    fun getAlarm(): Promise<Double?>
    fun get(key: String): Promise<Any?>
    fun put(key: String, value: Any?): Promise<Unit>
    fun delete(key: String): Promise<Boolean>
    fun deleteAll(): Promise<Unit>
    fun list(options: dynamic = definedExternally): Promise<dynamic>
}

internal external interface RawDurableObjectState {
    val id: RawDurableObjectId
    val storage: RawDurableObjectStorage
    fun waitUntil(promise: Promise<Any?>)
    fun blockConcurrencyWhile(callback: () -> Promise<Any?>): Promise<Any?>
}

internal external interface RawVectorizeVector {
    var id: String
    var values: Array<Number>
    var namespace: String?
    var metadata: dynamic
}

internal external interface RawVectorizeMatch {
    val id: String
    val score: Number
    val values: Array<Number>?
    val metadata: dynamic
}

internal external interface RawVectorizeMatches {
    val matches: Array<RawVectorizeMatch>
    val count: Number?
}

internal external interface RawVectorizeMutationResult {
    val ids: Array<String>?
    val count: Number?
}

internal external interface RawVectorizeQueryOptions {
    var topK: Number?
    var namespace: String?
    var returnValues: Boolean?
    var returnMetadata: String?
    var filter: dynamic
}

internal external interface RawVectorizeIndex {
    fun describe(): Promise<dynamic>
    fun insert(vectors: Array<RawVectorizeVector>): Promise<RawVectorizeMutationResult>
    fun upsert(vectors: Array<RawVectorizeVector>): Promise<RawVectorizeMutationResult>
    fun query(vector: Array<Number>, options: RawVectorizeQueryOptions = definedExternally): Promise<RawVectorizeMatches>
    fun getByIds(ids: Array<String>): Promise<Array<RawVectorizeVector>>
    fun deleteByIds(ids: Array<String>): Promise<RawVectorizeMutationResult>
}

@JsExport
class CloudflareContext internal constructor(
    private val env: CloudflareEnv,
    val executionContextOrNull: WorkerExecutionContext? = null,
    internal val honoOrNull: HonoContext? = null,
) {
    private val aiBindings = mutableMapOf<String, WorkersAI>()

    internal fun raw(name: String): Any? = env.asDynamic()[name]

    private fun <T> rawBindingOrNull(name: String): T? = raw(name).unsafeCast<T?>()

    fun d1OrNull(name: String): D1Database? = rawBindingOrNull<RawD1Database>(name)?.let { D1Database(it, name) }
    fun r2OrNull(name: String): R2Bucket? = rawBindingOrNull<RawR2Bucket>(name)?.let { R2Bucket(it, name) }
    fun kvOrNull(name: String): KvNamespace? = rawBindingOrNull<RawKvNamespace>(name)?.let { KvNamespace(it, name) }
    fun durableObjectOrNull(name: String): DurableObjectNamespace? = rawBindingOrNull<RawDurableObjectNamespace>(name)?.let { DurableObjectNamespace(it, name) }
    fun serviceOrNull(name: String): WorkerService? = rawBindingOrNull<RawServiceBinding>(name)?.let { WorkerService(it, name) }
    fun secretOrNull(name: String): String? = raw(name)?.toString()
    @JsExport.Ignore
    fun vectorOrNull(name: String): VectorIndex? = rawBindingOrNull<RawVectorizeIndex>(name)?.let { VectorIndex(it, name) }
    @JsExport.Ignore
    fun aiOrNull(name: String): WorkersAI? {
        val binding = rawBindingOrNull<RawWorkersAI>(name) ?: return null
        return aiBindings.getOrPut(name) { WorkersAI(binding, name) }
    }
    @JsExport.Ignore
    fun rateLimiterOrNull(name: String): RateLimiter? = rawBindingOrNull<RawRateLimiter>(name)?.let(::RateLimiter)
    internal fun hyperdriveOrNull(name: String): HyperdriveConfig? = rawBindingOrNull<RawHyperdrive>(name)?.let(::HyperdriveConfig)

    fun requireD1(name: String): D1Database = d1OrNull(name) ?: missingBinding(name, "D1Database")
    fun requireR2(name: String): R2Bucket = r2OrNull(name) ?: missingBinding(name, "R2Bucket")
    fun requireKv(name: String): KvNamespace = kvOrNull(name) ?: missingBinding(name, "KvNamespace")
    fun requireDurableObjects(name: String): DurableObjectNamespace = durableObjectOrNull(name) ?: missingBinding(name, "DurableObjectNamespace")
    fun requireService(name: String): WorkerService = serviceOrNull(name) ?: missingBinding(name, "Service")
    fun requireSecret(name: String): String = secretOrNull(name) ?: missingBinding(name, "String")
    @JsExport.Ignore
    fun requireVector(name: String): VectorIndex = vectorOrNull(name) ?: missingBinding(name, "VectorIndex")
    @JsExport.Ignore
    fun requireAI(name: String): WorkersAI = aiOrNull(name) ?: missingBinding(name, "WorkersAI")
    internal fun requireHyperdrive(name: String): HyperdriveConfig = hyperdriveOrNull(name) ?: missingBinding(name, "Hyperdrive")

    fun waitUntil(promise: Promise<Any?>) {
        (executionContextOrNull ?: error("Execution context is only available on request-bound CloudflareContext")).waitUntil(promise)
    }

    private fun <T> missingBinding(name: String, type: String): T {
        error("Missing Cloudflare binding '$name' for $type")
    }
}
