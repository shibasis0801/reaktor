package dev.shibasis.reaktor.service.contract

import dev.shibasis.reaktor.service.HttpMethod
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.milliseconds

@Serializable
data class Chunk(val text: String)

@Serializable
data class Total(val chunks: Int)

@Serializable
data class Wipe(val target: String)

@Serializable
data class Wiped(val count: Int)

@Serializable
data class Pay(val amount: Int)

@Serializable
data class Paid(val receipt: Int)

@Serializable
sealed interface VaultProblem {
    @Serializable
    @SerialName("overdrawn")
    data object Overdrawn : VaultProblem
}

open class Uploads : Service("test.uploads") {
    open val upload by clientStream<Chunk, Total>()
    open val echo by bidiStream<Chunk, Chunk>()
}

class UploadsServer : Uploads() {
    var uploads = 0

    override val upload = super.upload.handle { chunks ->
        uploads += 1
        Total(chunks.toList().size)
    }
    override val echo = super.echo.handle { chunks -> chunks.map { Chunk(it.text.uppercase()) } }
}

open class Vault : Service("test.vault") {
    open val wipe by post<Wipe, Wiped>("/wipe", effect = Effect.Destructive)
    open val pay by post<Pay, Paid>("/pay", idempotency = Idempotency.Keyed)
    open val balance by get<Unit, Paid>("/balance", effect = Effect.ReadOnly) mcp McpExposure.Read
    open val audit by post<Unit, Paid>("/audit", effect = Effect.Destructive) mcp McpExposure.Confirm
}

class VaultServer : Vault() {
    var wipes = 0
    var payments = 0
    var gate: CompletableDeferred<Unit>? = null
    var unavailableOnce = false

    override val wipe = super.wipe.handle {
        wipes += 1
        Wiped(wipes)
    }
    override val pay = super.pay.handle { request ->
        gate?.await()
        if (unavailableOnce) {
            unavailableOnce = false
            throw Unavailable("ledger briefly unavailable", 503)
        }
        payments += 1
        if (request.amount < 0) reject<VaultProblem>(VaultProblem.Overdrawn, 409, "Overdrawn")
        Paid(payments)
    }
    override val balance = super.balance.handle { Paid(payments) }
    override val audit = super.audit.handle { Paid(0) }
}

class Spy(private val label: String, private val seen: MutableList<String>) : Interceptor {
    override suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R {
        seen += "$label:${exchange.side}:${exchange.family}:${exchange.name}"
        return next(exchange)
    }
}

class Gatekeeper(private val refuse: Family) : Interceptor {
    override val position: Int get() = Position.Security
    override val sides: Set<Side> get() = setOf(Side.Server)

    override suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R {
        if (exchange.family == refuse) reject(401, "Signed-in callers only")
        return next(exchange)
    }
}

class Shedding : Interceptor {
    override val sides: Set<Side> get() = setOf(Side.Server)

    override suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R =
        throw Unavailable("Shedding load", 503)
}

/** A status the injected server answers with instead of serving, and whether it says the call never ran. */
class Injected(val status: Int, val notExecuted: Boolean = false)

fun injecting(served: Served<*>, hits: MutableList<Int>, answer: (Int) -> Injected?): HttpClient {
    val engine = MockEngine { request ->
        hits += hits.size + 1
        answer(hits.size)?.let { injected ->
            val headers = if (injected.notExecuted) headersOf(Metadata.NOT_EXECUTED, "1") else headersOf()
            return@MockEngine respond("""{"error":"injected"}""", HttpStatusCode.fromValue(injected.status), headers)
        }
        val inbound = Inbound(
            headers = request.headers.entries().associate { it.key to it.value.joinToString(",") },
            body = (request.body as? TextContent)?.text,
        )
        val outbound = served.dispatch(HttpMethod.valueOf(request.method.value), request.url.encodedPath, inbound)
        val headers = headersOf(*outbound.headers.map { it.key to listOf(it.value) }.toTypedArray())
        respond(outbound.body, HttpStatusCode.fromValue(outbound.status), headers)
    }
    return HttpClient(engine)
}

fun quickRetry() = Retry(backoff = listOf(1.milliseconds, 1.milliseconds))
