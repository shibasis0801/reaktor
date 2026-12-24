package dev.shibasis.reaktor.conductor.workspace.hybrid

import dev.shibasis.reaktor.conductor.ConductorJson
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Serializable data class AgentRemoteProfile(val host: String, val workspaceRoot: String, val launcher: String)

/** SSH uses the host's credentials and persistent supervisor. A disconnected client owns no work. */
internal class AgentRemoteWorkspace(private val profile: AgentRemoteProfile) {
    init {
        require(profile.host.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.@-]{0,200}"))) { "Use an SSH config host alias" }
        require(profile.workspaceRoot.startsWith("/") && profile.launcher.startsWith("/")) { "Remote workspace and launcher must be absolute POSIX paths" }
        require(listOf(profile.workspaceRoot, profile.launcher).none { '\n' in it || '\r' in it || '\u0000' in it })
    }
    fun command(): List<String> {
        fun quote(value: String) = "'" + value.replace("'", "'\"'\"'") + "'"
        return listOf("ssh", "-T", "-o", "BatchMode=yes", "-o", "ConnectTimeout=5", "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=2",
            profile.host, listOf(profile.launcher, "mcp", "--plain", "--dir", profile.workspaceRoot).joinToString(" ", transform = ::quote))
    }
    suspend fun exchange(message: String): JsonElement? = admission.withPermit {
        runInterruptible(remoteThreads) { run(message) }
    }

    private fun run(message: String): JsonElement? {
        val output = Files.createTempFile("reaktor-remote-", ".out")
        val errors = Files.createTempFile("reaktor-remote-", ".err")
        try {
            val process = ProcessBuilder(command()).redirectOutput(output.toFile()).redirectError(errors.toFile()).start()
            try {
                process.outputStream.bufferedWriter().use { it.appendLine(message) }
                check(process.waitFor(45, TimeUnit.SECONDS)) { "Remote observation timed out; inspect the saved run before retrying mutations" }
                check(process.exitValue() == 0) { "SSH connection failed. ${Files.readString(errors).takeLast(1000)}" }
                require(Files.size(output) <= 2_000_000)
                return Files.readString(output).trim().takeIf(String::isNotBlank)?.let(ConductorJson::parseToJsonElement)
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally { Files.deleteIfExists(output); Files.deleteIfExists(errors) }
    }

    private companion object {
        val remoteThreads = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("workspace-ssh/", 0).factory()).asCoroutineDispatcher()
        val admission = Semaphore(8)
    }
}
