package dev.shibasis.reaktor.tooling.database

import dev.shibasis.reaktor.cloud.InfrastructureSession
import dev.shibasis.reaktor.cloud.database.QueryReceipt
import dev.shibasis.reaktor.cloud.postgres.PostgresConnectionSpec
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.SafetyPolicy
import dev.shibasis.reaktor.tooling.TaskId
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.tooling.operation.DatabaseConnection
import dev.shibasis.reaktor.tooling.operation.DatabaseJvmClient
import dev.shibasis.reaktor.tooling.operation.DatabaseProvider
import dev.shibasis.reaktor.tooling.operation.DatabaseResultFormat
import dev.shibasis.reaktor.tooling.operation.DatabaseWrite
import dev.shibasis.reaktor.tooling.operation.DatabaseWriteJvmClient
import dev.shibasis.reaktor.tooling.operation.InfrastructureOperation
import dev.shibasis.reaktor.tooling.operation.JvmInfrastructureExecutor
import dev.shibasis.reaktor.tooling.operation.NativeExecutionRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.postgresql.util.PSQLException
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PostgresNativeEnvironmentTest {
    private val inspect = InfrastructureOperation.DatabaseRead(
        DatabaseProvider.Postgres,
        DatabaseConnection.PostgresEnvironment,
    )

    /** What the control plane plans for a Postgres read: the task's own keys beside the mapped credentials. */
    private fun planned(port: Int) = mapOf(
        "PATH" to "/opt/homebrew/bin:/usr/bin:/bin",
        "REMOTE_DEV_STATE" to "remote-dev-state",
        "ORG_GRADLE_PROJECT_dependeasy.environment" to "dev",
        "REAKTOR_ENVIRONMENT" to "dev",
        "PGHOST" to "127.0.0.1",
        "PGPORT" to port.toString(),
        "PGDATABASE" to "app_dev",
        "PGUSER" to "inspector_ro",
        "PGPASSWORD" to SECRET,
        "PGSSLMODE" to "disable",
        "REAKTOR_PG_INSPECTOR_POLICY" to "bounded-read-session",
    )

    @Test
    fun theSpecAloneRefusesAPlannedEnvironmentBeforeAnySocketOpens() {
        val refused = assertFailsWith<IllegalArgumentException> { PostgresConnectionSpec.fromScopedMap(planned(5432)) }
        assertTrue(refused.message.orEmpty().startsWith("Ambient OS environment maps are forbidden"), refused.message)
    }

    @Test
    fun aPlannedEnvironmentYieldsOnlyItsPostgresCredentials() {
        val spec = PostgresNativeEnvironment.connection(planned(15432))
        assertEquals("127.0.0.1", spec.host)
        assertEquals(15432, spec.port)
        assertEquals("app_dev", spec.database)
        assertEquals("inspector_ro", spec.user)
        assertEquals(SECRET, spec.credential.reveal())
        assertEquals("disable", spec.sslMode)
        assertEquals("bounded-read-session", spec.inspectorPolicy)
        assertFalse(SECRET in spec.toString())
    }

    @Test
    fun aWholeProcessEnvironmentIsStillRefused() {
        val ambient = planned(5432) + mapOf("HOME" to "/Users/operator", "USER" to "operator")
        val refused = assertFailsWith<IllegalArgumentException> { PostgresNativeEnvironment.connection(ambient) }
        assertTrue(refused.message.orEmpty().contains("HOME, USER"), refused.message)
    }

    @Test
    fun aMissingCredentialIsNamedRatherThanBlamedOnTheEnvironment() {
        val refused = assertFailsWith<IllegalArgumentException> {
            PostgresNativeEnvironment.connection(planned(5432) - "PGPASSWORD")
        }
        assertEquals("Missing PostgreSQL connection field PGPASSWORD", refused.message)
    }

    @Test
    fun aConnectionReadReachesTheServerWithEverySettingInTheStartupPacket() = PostgresWireProbe().use { probe ->
        val failure = assertFailsWith<PSQLException> {
            InfrastructureSession().use { DatabaseJvmClient(it).execute(inspect, planned(probe.port), 10_000) }
        }
        assertEquals(AUTHENTICATION_FAILED, failure.sqlState)
        val startup = probe.startup()
        assertEquals("inspector_ro", startup["user"])
        assertEquals("app_dev", startup["database"])
        assertEquals("reaktor-kernel", startup["application_name"])
        assertTrue(startup["extra_float_digits"] in setOf(null, "3"), "unexpected extra_float_digits: $startup")
        assertFalse("options" in startup, "no session setting may ride in the startup packet: $startup")
    }

    @Test
    fun aQueryReadKeepsTheServersErrorAndRedactsTheCredential() = PostgresWireProbe(quoted = SECRET).use { probe ->
        val directory = PosixFilePermissions.asFileAttribute(OWNER_DIRECTORY)
        val root = Files.createTempDirectory("postgres-native-", directory).toFile()
        try {
            val owner = PosixFilePermissions.asFileAttribute(OWNER_FILE)
            val query = Files.createTempFile(root.toPath(), "query-", ".sql", owner).toFile()
            query.writeText("SELECT id FROM notes")
            val result = Files.createTempFile(root.toPath(), "result-", ".data", owner).toFile()
            val read = InfrastructureOperation.DatabaseRead(
                DatabaseProvider.Postgres,
                DatabaseConnection.PostgresEnvironment,
                query.absolutePath,
                result.absolutePath,
                resultFormat = DatabaseResultFormat.QueryReceipt,
            )
            assertFailsWith<IllegalStateException> {
                InfrastructureSession().use { DatabaseJvmClient(it).execute(read, planned(probe.port), 10_000) }
            }
            val error = assertNotNull(Json.decodeFromString(QueryReceipt.serializer(), result.readText()).error)
            assertEquals(AUTHENTICATION_FAILED, error.code)
            assertTrue(error.message.startsWith("password authentication failed"), error.message)
            assertFalse(SECRET in error.message, error.message)
        } finally {
            root.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun aPlannedNativeReadFailsAtTheServerInsteadOfInTheAdapter() = PostgresWireProbe().use { probe ->
        val root = Files.createTempDirectory("postgres-native-plan").toFile()
        try {
            val request = NativeExecutionRequest.create(
                inspect,
                root,
                TaskId("database/postgres/inspect"),
                SafetyPolicy(SafetyClass.LiveRead),
                planned(probe.port),
                10_000,
            )
            val failure = assertFailsWith<PSQLException> { runBlocking { JvmInfrastructureExecutor().execute(request) } }
            assertEquals(AUTHENTICATION_FAILED, failure.sqlState)
            assertEquals("dev", request.plan.invocation.environment)
        } finally {
            root.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun aWriteReachesTheServerUnderItsOwnApplicationName() = PostgresWireProbe().use { probe ->
        val write = DatabaseWrite(
            DatabaseProvider.Postgres,
            DatabaseConnection.PostgresEnvironment,
            "UPDATE notes SET seen = true",
        )
        val failure = assertFailsWith<PSQLException> {
            InfrastructureSession().use { DatabaseWriteJvmClient(it).execute(write, planned(probe.port)) }
        }
        assertEquals(AUTHENTICATION_FAILED, failure.sqlState)
        assertEquals("reaktor-kernel-write", probe.startup()["application_name"])
    }

    private companion object {
        const val SECRET = "probe-credential-5f1c"
        const val AUTHENTICATION_FAILED = "28P01"
        val OWNER_DIRECTORY = PosixFilePermissions.fromString("rwx------")
        val OWNER_FILE = PosixFilePermissions.fromString("rw-------")
    }
}

/**
 * Enough of the PostgreSQL server protocol to receive a startup packet and refuse the login.
 *
 * Every SSL or GSS encryption request is declined, the startup parameters are recorded, and the reply is the error a
 * server sends for a wrong password. The reply quotes [quoted], so a test can prove the client redacts it.
 */
private class PostgresWireProbe(private val quoted: String = "") : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val first = CompletableFuture<Map<String, String>>()
    private val acceptor = Thread { serve() }.apply {
        isDaemon = true
        start()
    }

    val port: Int get() = server.localPort

    fun startup(): Map<String, String> = first.get(10, TimeUnit.SECONDS)

    private fun serve() {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                return
            }
            socket.use(::refuse)
        }
    }

    private fun refuse(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        val parameters = startupParameters(input, output)
        first.complete(parameters)
        output.write(errorResponse("password authentication failed for user \"${parameters["user"]}\" $quoted"))
        output.flush()
    }

    private fun startupParameters(input: DataInputStream, output: DataOutputStream): Map<String, String> {
        while (true) {
            val length = input.readInt()
            val code = input.readInt()
            val body = ByteArray(length - 8).also { input.readFully(it) }
            if (code == PROTOCOL_3) return decode(body)
            output.writeByte('N'.code)
            output.flush()
        }
    }

    private fun decode(body: ByteArray): Map<String, String> {
        val parts = String(body, Charsets.UTF_8).split('\u0000')
        return generateSequence(0) { it + 2 }
            .takeWhile { it + 1 < parts.size && parts[it].isNotEmpty() }
            .associate { parts[it] to parts[it + 1] }
    }

    private fun errorResponse(message: String): ByteArray {
        val fields = ByteArrayOutputStream()
        listOf('S' to "FATAL", 'V' to "FATAL", 'C' to "28P01", 'M' to message).forEach { (type, value) ->
            fields.write(type.code)
            fields.write(value.toByteArray(Charsets.UTF_8))
            fields.write(0)
        }
        fields.write(0)
        val body = fields.toByteArray()
        val frame = ByteArrayOutputStream()
        DataOutputStream(frame).apply {
            writeByte('E'.code)
            writeInt(body.size + 4)
            write(body)
            flush()
        }
        return frame.toByteArray()
    }

    override fun close() {
        server.close()
        acceptor.join(TimeUnit.SECONDS.toMillis(5))
    }

    private companion object {
        const val PROTOCOL_3 = 196_608
    }
}
