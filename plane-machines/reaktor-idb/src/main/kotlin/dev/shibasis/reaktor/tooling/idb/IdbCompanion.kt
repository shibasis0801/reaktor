package dev.shibasis.reaktor.tooling.idb

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Owns one `idb_companion` process and its listening address for the lifetime of one target. */
class IdbCompanion private constructor(
    process: Process,
    private val address: CompanionAddress,
    val udid: String,
) : AutoCloseable {
    private val ownedProcess = AtomicReference<Process?>(process)

    val endpoint: CompanionEndpoint get() = address.endpoint

    /** TCP port, or zero for a Unix socket. */
    val port: Int get() = (endpoint as? TcpEndpoint)?.port ?: 0

    fun client(): IdbCompanionClient {
        check(alive) { "idb_companion is closed for $udid" }
        return when (val target = endpoint) {
            is TcpEndpoint -> IdbCompanionClient(target)
            is UdsEndpoint -> IdbCompanionClient(target)
        }
    }

    val alive: Boolean get() = ownedProcess.get()?.isAlive == true

    @Synchronized
    override fun close() {
        val process = ownedProcess.getAndSet(null) ?: return
        try {
            process.destroy()
            if (!process.waitFor(3, TimeUnit.SECONDS)) stopForcibly(process)
        } catch (interrupted: InterruptedException) {
            try {
                stopForcibly(process)
            } finally {
                Thread.currentThread().interrupt()
            }
        } finally {
            if (!process.isAlive) address.close()
        }
    }

    private fun stopForcibly(process: Process) {
        process.destroyForcibly().onExit().orTimeout(3, TimeUnit.SECONDS).join()
    }

    private suspend fun awaitReady(timeoutMillis: Long) {
        val process = checkNotNull(ownedProcess.get())
        val ready = withTimeoutOrNull(timeoutMillis) {
            while (process.isAlive) {
                if (withContext(Dispatchers.IO) { address.accepts() }) return@withTimeoutOrNull true
                delay(100)
            }
            false
        }
        check(ready == true && process.isAlive) { "idb_companion did not start listening at $endpoint for $udid" }
    }

    companion object {
        /** Where Homebrew puts it, plus PATH. Named explicitly so a refusal can say what to install. */
        fun locate(): String? {
            val locations = System.getenv("PATH").orEmpty().split(File.pathSeparator).filter(String::isNotBlank)
            return (locations + listOf("/opt/homebrew/bin", "/usr/local/bin"))
                .map { File(it, "idb_companion") }.firstOrNull { it.isFile && it.canExecute() }?.absolutePath
        }

        /** The TCP entry point remains available for callers that use the companion's port. */
        suspend fun start(udid: String, port: Int = 0, readyTimeoutMillis: Long = 20_000): IdbCompanion =
            launch(udid, readyTimeoutMillis, { CompanionAddress.tcp(port) })

        suspend fun start(udid: String, endpoint: UdsEndpoint, readyTimeoutMillis: Long = 20_000): IdbCompanion =
            launch(udid, readyTimeoutMillis, { CompanionAddress.unix(endpoint) })

        /** With a configured directory, each companion gets a private socket beneath it. */
        suspend fun startLocal(
            udid: String,
            socketDirectory: Path? = configuredSocketDirectory(System.getenv("REAKTOR_IDB_SOCKET_DIR")),
            readyTimeoutMillis: Long = 20_000,
        ): IdbCompanion = if (socketDirectory == null) {
            start(udid, readyTimeoutMillis = readyTimeoutMillis)
        } else {
            launch(udid, readyTimeoutMillis, { CompanionAddress.local(socketDirectory) })
        }

        internal suspend fun launch(
            udid: String,
            readyTimeoutMillis: Long,
            bind: () -> CompanionAddress,
            spawn: (List<String>) -> Process = ::spawnProcess,
        ): IdbCompanion {
            require(readyTimeoutMillis > 0) { "Companion readiness timeout must be positive" }
            var owned: AutoCloseable? = null
            try {
                val companion = withContext(Dispatchers.IO) {
                    val bound = bind().also { owned = it }
                    val arguments = listOf("--udid", udid) + bound.arguments + listOf("--log-level", "info")
                    IdbCompanion(spawn(arguments), bound, udid).also { owned = it }
                }
                companion.awaitReady(readyTimeoutMillis)
                owned = null
                return companion
            } finally {
                val abandoned = owned
                if (abandoned != null) withContext(NonCancellable + Dispatchers.IO) { abandoned.close() }
            }
        }

        internal fun workingDirectory(start: File): File {
            val checkout = generateSequence(start.canonicalFile) { it.parentFile }
                .firstOrNull { it.resolve(".git").exists() }
                ?: File(System.getProperty("user.home"))
            return checkout.resolve(".stash/idb")
        }

        private fun spawnProcess(arguments: List<String>): Process {
            val binary = locate() ?: error("idb_companion is not installed. brew install idb-companion")
            val directory = workingDirectory(File(System.getProperty("user.dir")))
            Files.createDirectories(directory.toPath())
            val command = listOf(binary) + arguments
            val secured = if ("--grpc-domain-sock" in arguments) {
                val privateSocketLaunch = """
                    umask 077 || exit
                    exec "${'$'}@"
                """.trimIndent()
                listOf("/bin/sh", "-c", privateSocketLaunch, "idb_companion") + command
            } else {
                command
            }
            return ProcessBuilder(secured).directory(directory)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        }
    }
}
