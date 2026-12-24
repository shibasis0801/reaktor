package dev.shibasis.reaktor.conductor.workspace.service

import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.digest
import dev.shibasis.reaktor.conductor.workspace.of
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.util.concurrent.TimeUnit

/** The OS owns the service; every desktop/CLI connection is only a client. */
object AgentBackgroundService {
    @Synchronized fun connect(root: File, command: List<String>, directory: Path = AgentWorkspaceConnection.defaultDirectory(root)): AgentWorkspaceConnection {
        AgentWorkspaceRoots.refusal(root)?.let { throw IllegalArgumentException(it) }
        runCatching { AgentWorkspaceConnection.open(root, directory, allowStart = false) }.getOrNull()?.let { return it }
        privateDirectory(directory)
        if (!Files.exists(directory.resolve("service.log"))) atomicWrite(directory.resolve("service.log"), "")
        FileChannel.open(directory.resolve("service-install.lock"), CREATE, WRITE).use { channel -> channel.lock().use install@{
            if (!System.getProperty("os.name").lowercase().contains("mac")) {
                PlatformAgentService.start(root, snapshotServiceCommand(command, directory), directory)
                return@install
            }
            val label = label(root)
            val domain = "gui/${uid()}"
            val owned = directory.resolve("launch-agent.plist")
            val plist = if (AgentWorkspaceRoots.temporary(root)) owned
                else Path.of(System.getProperty("user.home"), "Library", "LaunchAgents").also { Files.createDirectories(it) }.resolve("$label.plist")
            if (plist != owned && Files.exists(plist)) {
                check(Files.exists(owned) && Files.readString(plist) == Files.readString(owned)) { "The background service configuration was edited outside Reaktor: $plist" }
            }
            val loaded = run(listOf("/bin/launchctl", "print", "$domain/$label")).first == 0
            if (!loaded) {
                val content = configuration(label, snapshotServiceCommand(command, directory), root, directory)
                atomicWrite(owned, content)
                if (plist != owned) atomicWrite(plist, content)
                val result = run(listOf("/bin/launchctl", "bootstrap", domain, plist.toString()))
                check(result.first == 0 || run(listOf("/bin/launchctl", "print", "$domain/$label")).first == 0) {
                    "Could not start background service: ${result.second.take(500)}"
                }
            }
        } }
        val readyBy = System.nanoTime() + TimeUnit.MINUTES.toNanos(5)
        while (System.nanoTime() < readyBy) {
            runCatching { AgentWorkspaceConnection.open(root, directory, allowStart = false) }.getOrNull()?.let { return it }
            Thread.sleep(100)
        }
        error("Background service did not publish its endpoint. Inspect ${directory.resolve("service.log")}")
    }

    fun label(root: File) = "build.reaktor.agents.${digest(root.canonicalPath).take(24)}"

    internal fun uid(): Int {
        val probe = Files.createTempFile("reaktor-uid", ".probe")
        return try { Files.getAttribute(probe, "unix:uid") as Int } finally { Files.deleteIfExists(probe) }
    }

    fun stop(root: File): String {
        if (!System.getProperty("os.name").lowercase().contains("mac")) return PlatformAgentService.stop(root)
        val label = label(root)
        val domain = "gui/${uid()}"
        val result = run(listOf("/bin/launchctl", "bootout", "$domain/$label"))
        check(result.first == 0) { "Could not stop background service: ${result.second.take(500)}" }
        return "Background service stopped; unfinished tasks remain checkpointed. It can recover them on the next start or macOS login."
    }

    suspend fun upgrade(root: File, command: List<String>, directory: Path = AgentWorkspaceConnection.defaultDirectory(root)): AgentWorkspaceConnection {
        val image = snapshotServiceCommand(command, directory)
        val client = AgentWorkspaceConnection.open(root, directory, allowStart = false)
        try {
            val previousPid = requireNotNull(client.info().service).processId
            var busy = 1
            kotlinx.coroutines.withTimeout(5 * 60 * 1000L) {
                while (busy > 0) {
                    busy = client.call("agent_service_drain", kotlinx.serialization.json.buildJsonObject { put("enabled", kotlinx.serialization.json.JsonPrimitive(true)) })
                        .let { it as kotlinx.serialization.json.JsonObject }.getValue("activeRuns").let { (it as kotlinx.serialization.json.JsonPrimitive).content.toInt() }
                    if (busy > 0) kotlinx.coroutines.delay(1000)
                }
            }
            stop(root)
            // A supervisor can acknowledge stop before the JVM releases its endpoint and lease.
            kotlinx.coroutines.withTimeout(30000) {
                while (ProcessHandle.of(previousPid).map { it.isAlive }.orElse(false)) kotlinx.coroutines.delay(100)
            }
            PlatformAgentService.removeForUpgrade(root)
            return connect(root, image, directory)
        } catch (failure: Exception) {
            runCatching { client.call("agent_service_drain", kotlinx.serialization.json.buildJsonObject { put("enabled", kotlinx.serialization.json.JsonPrimitive(false)) }) }
            throw failure
        } finally { client.close() }
    }

    internal fun configuration(label: String, command: List<String>, root: File, directory: Path): String {
        require(command.isNotEmpty() && File(command.first()).isAbsolute)
        fun xml(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        fun string(value: String) = "<string>${xml(value)}</string>"
        return """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key>${string(label)}
<key>ProgramArguments</key><array>${command.joinToString("") { string(it) }}</array>
<key>WorkingDirectory</key>${string(root.canonicalPath)}
<key>KeepAlive</key><dict><key>PathState</key><dict><key>${xml(root.canonicalPath)}</key><true/></dict></dict>
<key>RunAtLoad</key><true/>
<key>ThrottleInterval</key><integer>10</integer>
<key>ExitTimeOut</key><integer>20</integer>
<key>AbandonProcessGroup</key><false/>
<key>ProcessType</key><string>Standard</string>
<key>EnvironmentVariables</key><dict><key>REAKTOR_AGENT_SUPERVISOR</key><string>launchd</string><key>PATH</key>${string(agentServicePath())}</dict>
<key>StandardOutPath</key>${string(directory.resolve("service.log").toString())}
<key>StandardErrorPath</key>${string(directory.resolve("service.log").toString())}
</dict></plist>
"""
    }

    internal fun run(command: List<String>, fullOutput: Boolean = false): Pair<Int, String> {
        val output = Files.createTempFile("reaktor-service-", ".log").toFile()
        return try {
            val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output).start()
            check(process.waitFor(10, TimeUnit.SECONDS)) { process.destroyForcibly(); "Service manager timed out" }
            val text = output.readText()
            process.exitValue() to if (fullOutput) text else text.take(16000)
        } finally { output.delete() }
    }
}
