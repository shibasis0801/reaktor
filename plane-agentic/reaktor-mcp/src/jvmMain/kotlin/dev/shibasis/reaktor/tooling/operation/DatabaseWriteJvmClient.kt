package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.cloud.InfrastructureSession
import dev.shibasis.reaktor.cloud.clickhouse.ClickHouseJvmClient
import dev.shibasis.reaktor.cloud.cloudflare.D1JvmClient
import dev.shibasis.reaktor.cloud.database.QueryReceipt
import dev.shibasis.reaktor.cloud.database.WriteStatement
import dev.shibasis.reaktor.cloud.database.safety.AdmissionVerification
import dev.shibasis.reaktor.cloud.database.safety.FailureEvidence
import dev.shibasis.reaktor.cloud.database.safety.StoreEngine
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmission
import dev.shibasis.reaktor.cloud.database.safety.WriteFailure
import dev.shibasis.reaktor.cloud.database.safety.WriteNotDispatched
import dev.shibasis.reaktor.cloud.database.safety.WriteOutcome
import dev.shibasis.reaktor.cloud.database.safety.WriteOutcomes
import dev.shibasis.reaktor.cloud.database.safety.WritePhase
import dev.shibasis.reaktor.cloud.database.safety.WriteRejected
import dev.shibasis.reaktor.cloud.database.safety.WriteTarget
import dev.shibasis.reaktor.cloud.http.ProviderHttpFailure
import dev.shibasis.reaktor.cloud.memgraph.MemgraphJvmClient
import dev.shibasis.reaktor.cloud.postgres.PostgresJvmClient
import dev.shibasis.reaktor.tooling.database.PostgresNativeEnvironment
import kotlinx.serialization.json.Json
import org.neo4j.driver.exceptions.Neo4jException
import org.postgresql.util.PSQLException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.http.HttpConnectTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.util.concurrent.CancellationException

data class DatabaseWrite(
    val engine: DatabaseProvider,
    val connection: DatabaseConnection,
    override val statement: String,
    override val maxRows: Int = 500,
    override val timeoutMillis: Long = 20_000,
) : WriteStatement {
    init {
        require(statement.isNotBlank() && statement.toByteArray().size <= 262_144) {
            "A write must be between 1 byte and 256 KiB"
        }
        require(maxRows in 1..500) { "The row limit must be between 1 and 500" }
        require(timeoutMillis in 1_000..20_000) { "The write timeout must be between 1 and 20 seconds" }
    }

    override fun toString() = "DatabaseWrite($engine, statement redacted)"
}

/** One settled write: the outcome the engine's answer proves and, when it committed, its receipt. */
data class WriteSettlement(val outcome: WriteOutcome, val receipt: QueryReceipt?)

/** The digest a write admission binds for this connection; executors recompute it right before dispatch. */
fun DatabaseConnection.writeDigest(): String =
    WriteTarget.connectionDigest(Json.encodeToString(DatabaseConnection.serializer(), this))

class DatabaseWriteJvmClient(private val session: InfrastructureSession) {
    /** Runs a write and returns its receipt, throwing whatever the engine threw. Admitted writes use [apply]. */
    fun execute(write: DatabaseWrite, environment: Map<String, String>): QueryReceipt =
        prepare(write, environment)().also { it.validate(write.maxRows, it.provider) }

    /**
     * Sends one write to its engine. A failure before the statement leaves this process is raised as
     * [WriteNotDispatched], so a caller can tell it apart from a failure after dispatch.
     */
    fun dispatch(write: DatabaseWrite, environment: Map<String, String>): QueryReceipt {
        val send = runCatching { prepare(write, environment) }.getOrElse { failure ->
            if (failure is Error) throw failure
            throw WriteNotDispatched(failure.message ?: "The write could not be prepared", failure)
        }
        return send()
    }

    /** Dispatches one admitted write and settles its outcome from what the engine answered. */
    fun apply(
        admission: WriteAdmission,
        write: DatabaseWrite,
        environment: Map<String, String>,
        nowMillis: Long = System.currentTimeMillis(),
    ): WriteSettlement =
        WriteSettlements.settle(admission, write, nowMillis, WriteFailures.secrets(environment)) {
            dispatch(write, environment)
        }

    private fun prepare(write: DatabaseWrite, environment: Map<String, String>): () -> QueryReceipt =
        when (write.engine) {
            DatabaseProvider.Postgres -> postgres(write, environment)
            DatabaseProvider.ClickHouse -> clickHouse(write, environment)
            DatabaseProvider.Memgraph -> memgraph(write, environment)
            DatabaseProvider.D1 -> d1(write)
            DatabaseProvider.PubSub, DatabaseProvider.SQLite -> error("${write.engine} has no write adapter")
        }

    private fun postgres(write: DatabaseWrite, environment: Map<String, String>): () -> QueryReceipt {
        val clusterService = write.connection as? DatabaseConnection.KubernetesService
        require(clusterService != null || write.connection == DatabaseConnection.PostgresEnvironment) {
            "Expected a PostgreSQL environment or Kubernetes service connection"
        }
        val spec = PostgresNativeEnvironment.connection(environment)
        return { PostgresJvmClient(session).write(write, spec, clusterService) }
    }

    private fun clickHouse(write: DatabaseWrite, environment: Map<String, String>): () -> QueryReceipt {
        val service = write.connection.kubernetesService()
        return { ClickHouseJvmClient(session).write(service, write, environment) }
    }

    private fun memgraph(write: DatabaseWrite, environment: Map<String, String>): () -> QueryReceipt {
        val service = write.connection.kubernetesService()
        return { MemgraphJvmClient(session).write(service, write, environment) }
    }

    private fun d1(write: DatabaseWrite): () -> QueryReceipt {
        val database = write.connection.cloudflareD1()
        return { D1JvmClient(session).write(database, write) }
    }
}

/**
 * Runs one admitted write through its phases. The admission is re-verified against the exact statement, engine and
 * connection first; the receipt is validated only after the engine acknowledged, so a receipt problem never turns a
 * committed write into a reported failure.
 */
object WriteSettlements {
    fun settle(
        admission: WriteAdmission,
        write: DatabaseWrite,
        nowMillis: Long,
        secrets: Collection<String> = emptyList(),
        dispatch: () -> QueryReceipt,
    ): WriteSettlement {
        verification(admission, write, nowMillis)?.let { return it }
        val receipt = runCatching { dispatch() }.getOrElse { failure ->
            return settled(admission, WriteFailures.of(failure, WritePhase.Dispatch, secrets))
        }
        val problem = runCatching { receipt.validate(write.maxRows, receipt.provider) }.exceptionOrNull()
        val detail = problem?.let { WriteFailures.message(it, secrets) }
        return WriteSettlement(WriteOutcome.Committed(admission.bindingDigest, detail), receipt)
    }

    /** Settles a write whose own preparation, such as loading its credentials, failed before dispatch. */
    fun unprepared(
        admission: WriteAdmission,
        failure: Throwable,
        secrets: Collection<String> = emptyList(),
    ): WriteSettlement = settled(admission, WriteFailures.of(failure, WritePhase.Prepare, secrets))

    private fun verification(admission: WriteAdmission, write: DatabaseWrite, nowMillis: Long): WriteSettlement? {
        val engine = StoreEngine.entries.firstOrNull { it.name == write.engine.name }
        val verdict =
            if (engine == null) {
                AdmissionVerification.Refused("no_write_adapter", "${write.engine} has no write adapter")
            } else {
                admission.verify(write.statement, engine, write.connection.writeDigest(), nowMillis)
            }
        if (verdict !is AdmissionVerification.Refused) return null
        val refusal = WriteFailure(WritePhase.Admission, FailureEvidence.NotDispatched, verdict.code, verdict.detail)
        return settled(admission, refusal)
    }

    private fun settled(admission: WriteAdmission, failure: WriteFailure) =
        WriteSettlement(WriteOutcomes.settle(admission, failure), null)
}

/**
 * Reads what a JVM failure proves about whether an engine received and applied a write. Anything it cannot place is
 * [FailureEvidence.Unclassified], which settles as an unknown outcome, never as a rollback.
 */
object WriteFailures {
    private const val MESSAGE_CHARS = 1_024
    private const val CONNECTION_CLASS = "08"
    private val secretKeys = listOf("PASSWORD", "SECRET", "TOKEN", "KEY")
    private val postgresBeforeDispatch = setOf("08001", "08004", "28000", "28P01", "3D000", "53300", "57P03")
    private val clickHouseBeforeExecution = setOf(16, 46, 47, 60, 62, 81, 164, 192, 193, 497, 516)
    private val clickHouseCode = Regex("""Code:\s*(\d+)""")
    private val gatewayStatuses = setOf(502, 503, 504)

    fun of(failure: Throwable, phase: WritePhase, secrets: Collection<String> = emptyList()): WriteFailure {
        if (failure is Error) throw failure
        val (evidence, code) =
            if (phase == WritePhase.Dispatch) evidenceOf(failure) else FailureEvidence.NotDispatched to null
        return WriteFailure(phase, evidence, code, message(failure, secrets))
    }

    fun secrets(environment: Map<String, String>): List<String> =
        environment.filterKeys { key -> secretKeys.any { it in key.uppercase() } }.values.filter(String::isNotBlank)

    fun message(failure: Throwable, secrets: Collection<String>): String {
        val text = failure.message?.takeIf(String::isNotBlank) ?: failure::class.simpleName ?: "The write failed"
        val redacted =
            secrets.sortedByDescending(String::length).fold(text) { current, secret ->
                current.replace(secret, "[redacted]")
            }
        return redacted.take(MESSAGE_CHARS)
    }

    private fun evidenceOf(failure: Throwable): Pair<FailureEvidence, String?> {
        val chain = generateSequence(failure) { it.cause?.takeIf { cause -> cause !== it } }.take(16).toList()
        return declared(chain)
            ?: interrupted(chain)
            ?: postgres(chain)
            ?: graph(chain)
            ?: http(chain)
            ?: network(chain)
            ?: (FailureEvidence.Unclassified to null)
    }

    private fun declared(chain: List<Throwable>): Pair<FailureEvidence, String?>? {
        chain.firstOrNull { it is WriteNotDispatched }?.let { return FailureEvidence.NotDispatched to "not_dispatched" }
        val rejected = chain.firstNotNullOfOrNull { it as? WriteRejected } ?: return null
        return FailureEvidence.ServerRejected to rejected.code
    }

    private fun interrupted(chain: List<Throwable>): Pair<FailureEvidence, String?>? {
        val stopped =
            chain.any { cause ->
                when (cause) {
                    is SocketTimeoutException -> false
                    is InterruptedException, is InterruptedIOException, is ClosedByInterruptException -> true
                    is CancellationException -> true
                    else -> false
                }
            }
        return if (stopped) FailureEvidence.Interrupted to "interrupted" else null
    }

    private fun postgres(chain: List<Throwable>): Pair<FailureEvidence, String?>? {
        val failure = chain.firstNotNullOfOrNull { it as? PSQLException } ?: return null
        val state = failure.sqlState
        val evidence =
            when {
                state in postgresBeforeDispatch -> FailureEvidence.NotDispatched
                state == null || state.startsWith(CONNECTION_CLASS) -> FailureEvidence.TransportLost
                failure.serverErrorMessage != null -> FailureEvidence.ServerRejected
                else -> FailureEvidence.Unclassified
            }
        return evidence to state
    }

    /**
     * Neo4j driver failures are placed by the simple names in their class lineage, so a driver release that moves or
     * renames a class degrades to an unknown outcome rather than to a false claim.
     */
    private fun graph(chain: List<Throwable>): Pair<FailureEvidence, String?>? {
        val failure = chain.firstNotNullOfOrNull { it as? Neo4jException } ?: return null
        val lineage = generateSequence<Class<*>>(failure.javaClass) { it.superclass }.map { it.simpleName }.toSet()
        val evidence =
            when {
                "AuthenticationException" in lineage -> FailureEvidence.NotDispatched
                "ServiceUnavailableException" in lineage -> FailureEvidence.TransportLost
                "SessionExpiredException" in lineage -> FailureEvidence.TransportLost
                "ClientException" in lineage -> FailureEvidence.ServerRejected
                "TransientException" in lineage -> FailureEvidence.ServerRejected
                "DatabaseException" in lineage -> FailureEvidence.ServerRejected
                else -> FailureEvidence.Unclassified
            }
        return evidence to failure.code()
    }

    private fun http(chain: List<Throwable>): Pair<FailureEvidence, String?>? {
        val failure = chain.firstNotNullOfOrNull { it as? ProviderHttpFailure } ?: return null
        val engineCode = clickHouseCode.find(failure.privateBody)?.groupValues?.get(1)?.toIntOrNull()
        val evidence =
            when {
                failure.status == 401 || failure.status == 403 -> FailureEvidence.NotDispatched
                engineCode in clickHouseBeforeExecution -> FailureEvidence.NotDispatched
                failure.status in gatewayStatuses -> FailureEvidence.TransportLost
                else -> FailureEvidence.ServerRejected
            }
        return evidence to "http_${failure.status}"
    }

    private fun network(chain: List<Throwable>): Pair<FailureEvidence, String?>? =
        when {
            chain.any { it.beforeConnection() } -> FailureEvidence.NotDispatched to "connect"
            chain.any { it is IOException } -> FailureEvidence.TransportLost to "io"
            else -> null
        }

    private fun Throwable.beforeConnection(): Boolean =
        when (this) {
            is ConnectException, is UnknownHostException, is NoRouteToHostException -> true
            is PortUnreachableException, is HttpConnectTimeoutException -> true
            else -> false
        }
}
