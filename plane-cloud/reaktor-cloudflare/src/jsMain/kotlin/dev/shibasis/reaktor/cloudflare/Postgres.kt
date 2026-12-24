package dev.shibasis.reaktor.cloudflare

import dev.shibasis.reaktor.cloudflare.runtime.bindingWrite
import dev.shibasis.reaktor.graph.Uses
import dev.shibasis.reaktor.graph.uses
import dev.shibasis.reaktor.portgraph.port.PortCapability
import dev.shibasis.reaktor.service.Request
import dev.shibasis.reaktor.service.contract.exchange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.await
import kotlinx.coroutines.promise
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import org.khronos.webgl.Uint8Array
import kotlin.js.Date
import kotlin.js.Promise
import kotlin.js.jsTypeOf

@JsModule("postgres")
@JsNonModule
private external fun postgresModule(
    connectionString: String,
    options: dynamic = definedExternally,
): dynamic

private const val DescribedStatementLimit = 1024
private val describedParameterTypes = LinkedHashMap<String, Any>()
private val describeSkipped: dynamic = js("({ get: function () { return false }, set: function () {} })")

private fun declaredType(value: Any?): Int = when {
    value is Date -> 1184
    value is Uint8Array -> 17
    value is Boolean -> 16
    jsTypeOf(value) == "bigint" -> 20
    value is Array<*> -> declaredType(value.firstOrNull())
    else -> 0
}

private fun SqlStatement.signature(bindingName: String?): String =
    params.joinToString(",", prefix = "${bindingName.orEmpty()}\n", postfix = "\n") { declaredType(it).toString() } + query

private fun describedTypes(signature: String): Any? =
    describedParameterTypes.remove(signature)?.also { describedParameterTypes[signature] = it }

private fun describe(signature: String, types: dynamic) {
    describedParameterTypes.remove(signature)
    describedParameterTypes[signature] = types.slice().unsafeCast<Any>()
    if (describedParameterTypes.size > DescribedStatementLimit) describedParameterTypes.remove(describedParameterTypes.keys.first())
}

private fun SqlStatement.described(types: dynamic, serializers: dynamic): Array<Any?>? {
    val values = arrayOfNulls<Any?>(params.size)
    for (index in params.indices) {
        val value = params[index]
        val serializer = serializers[types[index]]
        values[index] = if (value == null || declaredType(value) != 0 || serializer == null) value else {
            val serialized: dynamic = serializer(value)
            if (serializer(serialized) != serialized) return null
            serialized
        }
    }
    return values
}

class PostgresOptionsBuilder {
    var max: Int = 1
    var fetchTypes: Boolean = false
    var connectTimeoutSeconds: Int = DefaultConnectTimeoutSeconds
    var statementTimeoutMillis: Int = DefaultStatementTimeoutMillis

    internal fun toJs(): dynamic {
        val options = js("({})")
        options.max = max
        options.fetch_types = fetchTypes
        if (connectTimeoutSeconds > 0) options.connect_timeout = connectTimeoutSeconds
        if (statementTimeoutMillis > 0) {
            val connection = js("({})")
            connection.statement_timeout = statementTimeoutMillis
            options.connection = connection
        }
        return options
    }
}

private const val DefaultConnectTimeoutSeconds = 10
private const val DefaultStatementTimeoutMillis = 15_000

internal class HyperdriveConfig internal constructor(
    private val raw: RawHyperdrive,
) {
    val connectionString: String
        get() = raw.connectionString
}

class PostgresDatabase internal constructor(
    private val client: dynamic,
    private val transactional: Boolean = false,
    private val bindingName: String? = null,
    private val serializers: dynamic = client.options?.serializers,
) {
    suspend fun <T> transaction(block: suspend PostgresDatabase.() -> T): T = supervisorScope {
        check(!transactional) { "Nested Postgres transactions are not supported" }
        val pending = client.begin { connection: dynamic ->
            promise { PostgresDatabase(connection, transactional = true, bindingName = bindingName, serializers = serializers).block() }
        }.unsafeCast<Promise<T>>()
        try { pending.await() }
        catch (cancelled: CancellationException) {
            withContext(NonCancellable) { runCatching { pending.await() } }
            throw cancelled
        }
    }

    suspend fun rawRows(statement: SqlStatement): List<SqlRow> =
        bindingWrite(bindingName, "query") {
            val signature = if (statement.params.isNotEmpty() && serializers != null) statement.signature(bindingName) else null
            val described = signature?.let(::describedTypes)?.let { types -> runCatching { statement.described(types, serializers) }.getOrNull() }
            val query = client.unsafe(statement.query, described ?: statement.params)
            if (described != null) js("Object").defineProperty(query, "describeFirst", describeSkipped)
            val result = try {
                query.unsafeCast<Promise<Array<dynamic>>>().await()
            } catch (failure: Throwable) {
                if (signature != null) describedParameterTypes.remove(signature)
                throw failure
            }
            val types = result.asDynamic().statement?.types
            if (signature != null && types != null) describe(signature, types)
            result.map(::SqlRow)
        }

    suspend fun rawRows(
        template: String,
        vararg arguments: Any?,
    ): List<SqlRow> = rawRows(postgresQuery(template, *arguments))

    suspend fun rawRows(build: SqlBuilder.() -> Unit): List<SqlRow> =
        rawRows(postgresQuery(build))

    suspend inline fun <reified T> rows(statement: SqlStatement): List<T> =
        rawRows(statement).map(SqlRow::decode)

    suspend inline fun <reified T> rows(
        template: String,
        vararg arguments: Any?,
    ): List<T> = rows(postgresQuery(template, *arguments))

    suspend inline fun <T> rows(
        statement: SqlStatement,
        noinline decode: SqlRowDecoder.() -> T,
    ): List<T> = rawRows(statement).map { it.decode(decode) }

    suspend inline fun <T> rows(
        template: String,
        vararg arguments: Any?,
        noinline decode: SqlRowDecoder.() -> T,
    ): List<T> = rows(postgresQuery(template, *arguments), decode)

    suspend inline fun <T> rows(
        noinline build: SqlBuilder.() -> Unit,
        noinline decode: SqlRowDecoder.() -> T,
    ): List<T> = rows(postgresQuery(build), decode)

    suspend fun rawFirstOrNull(statement: SqlStatement): SqlRow? =
        rawRows(statement).firstOrNull()

    suspend fun rawFirstOrNull(
        template: String,
        vararg arguments: Any?,
    ): SqlRow? = rawFirstOrNull(postgresQuery(template, *arguments))

    suspend fun rawFirstOrNull(build: SqlBuilder.() -> Unit): SqlRow? =
        rawFirstOrNull(postgresQuery(build))

    suspend inline fun <reified T> firstOrNull(statement: SqlStatement): T? =
        rawFirstOrNull(statement)?.decode()

    suspend inline fun <reified T> firstOrNull(
        template: String,
        vararg arguments: Any?,
    ): T? = firstOrNull(postgresQuery(template, *arguments))

    suspend inline fun <T> firstOrNull(
        statement: SqlStatement,
        noinline decode: SqlRowDecoder.() -> T,
    ): T? = rawFirstOrNull(statement)?.decode(decode)

    suspend inline fun <T> firstOrNull(
        template: String,
        vararg arguments: Any?,
        noinline decode: SqlRowDecoder.() -> T,
    ): T? = firstOrNull(postgresQuery(template, *arguments), decode)

    suspend inline fun <T> firstOrNull(
        noinline build: SqlBuilder.() -> Unit,
        noinline decode: SqlRowDecoder.() -> T,
    ): T? = firstOrNull(postgresQuery(build), decode)

    suspend fun string(
        statement: SqlStatement,
        columnName: String,
    ): String? = rawFirstOrNull(statement)?.string(columnName)

    suspend fun string(
        columnName: String,
        template: String,
        vararg arguments: Any?,
    ): String? = string(postgresQuery(template, *arguments), columnName)

    suspend fun string(
        columnName: String,
        build: SqlBuilder.() -> Unit,
    ): String? = string(postgresQuery(build), columnName)

    suspend fun close() {
        check(!transactional) { "The transaction owns its connection" }
        val result = client.end()
        if (result != null && isPromiseLike(result)) {
            result.unsafeCast<Promise<Any?>>().await()
        }
    }

    @PublishedApi
    internal suspend fun release(context: CloudflareContext) {
        check(!transactional) { "The transaction owns its connection" }
        val ending = Promise.resolve<Any?>(client.end())
        val execution = context.executionContextOrNull
        if (execution == null) ending.await()
        else execution.waitUntil(ending.catch { failure -> console.error("Postgres close failed:", failure) })
    }
}

internal fun HyperdriveConfig.connectPostgres(
    bindingName: String? = null,
    configure: PostgresOptionsBuilder.() -> Unit = {},
): PostgresDatabase =
    PostgresDatabase(
        postgresModule(
            connectionString,
            PostgresOptionsBuilder().apply(configure).toJs(),
        ),
        bindingName = bindingName,
    )

class PostgresBinding internal constructor(
    internal val name: String,
    internal val configure: PostgresOptionsBuilder.() -> Unit = {},
)

fun postgres(
    name: String,
    configure: PostgresOptionsBuilder.() -> Unit = {},
): PostgresBinding = PostgresBinding(name, configure)

class PostgresPort internal constructor(private val binding: PostgresBinding, private val uses: Uses) {
    suspend operator fun <T> invoke(block: suspend PostgresDatabase.() -> T): T =
        uses { exchange().cloudflare.postgres(binding, block = block) }
}

fun PortCapability.uses(binding: PostgresBinding): PostgresPort = PostgresPort(binding, uses(binding.name))

fun CloudflareContext.postgres(
    binding: PostgresBinding,
    configure: PostgresOptionsBuilder.() -> Unit = {},
): PostgresDatabase =
    requireHyperdrive(binding.name).connectPostgres(binding.name) {
        binding.configure(this)
        configure()
    }

suspend inline fun <T> CloudflareContext.postgres(
    binding: PostgresBinding,
    noinline configure: PostgresOptionsBuilder.() -> Unit = {},
    block: suspend PostgresDatabase.() -> T,
): T {
    val database = postgres(binding, configure)
    try {
        return database.block()
    } finally {
        database.release(this)
    }
}

suspend inline fun <T> CloudflareRequest.postgres(
    binding: PostgresBinding,
    noinline configure: PostgresOptionsBuilder.() -> Unit = {},
    block: suspend PostgresDatabase.() -> T,
): T = context.postgres(binding, configure, block)

suspend inline fun <T> Request.postgres(
    binding: PostgresBinding,
    noinline configure: PostgresOptionsBuilder.() -> Unit = {},
    block: suspend PostgresDatabase.() -> T,
): T = context.postgres(binding, configure, block)

private fun isPromiseLike(value: dynamic): Boolean =
    value != null && jsTypeOf(value.then) == "function"
