package dev.shibasis.dependeasy.model.deploy

import dev.shibasis.dependeasy.model.ToolRef
import dev.shibasis.dependeasy.model.jvm.RuntimeMemoryProfile
import kotlinx.serialization.Serializable

@Serializable
data class ServerImageSpec(val jar: String, val repository: String, val dockerHost: String, val javaVersion: Int,
    val builder: String, val runImage: String, val tool: ToolRef,
    val memory: RuntimeMemoryProfile = RuntimeMemoryProfile.ServerThroughput) {
    init {
        require(repository.matches(Regex("[a-z0-9][a-z0-9./_-]+"))) { "Registry declaration must be an untagged repository" }
        require(java.net.URI(dockerHost).scheme == "unix") { "Buildpack requires the execution host's local Docker socket" }
        require(javaVersion > 0)
        require(memory.isServerJvm) { "Server image requires a server JVM memory profile, got $memory" }
        require(listOf(builder, runImage).all { it.matches(Regex("[a-z0-9][a-z0-9./_-]+@sha256:[0-9a-f]{64}")) }) {
            "Buildpack base images must be pinned by manifest digest"
        }
    }
}

@Serializable
data class BuiltServerImage(val configDigest: String, val reference: String, val jarDigest: String)

@Serializable
data class PublishedServerImage(val image: String, val configDigest: String, val jarDigest: String)
