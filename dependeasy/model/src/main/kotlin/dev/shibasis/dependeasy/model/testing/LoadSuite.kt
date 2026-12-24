package dev.shibasis.dependeasy.model.testing

import dev.shibasis.dependeasy.model.Environment
import dev.shibasis.dependeasy.model.PackageScript
import kotlinx.serialization.Serializable

@Serializable
enum class VerificationEffect { LiveRead, NonProductionWrite }

@Serializable
data class VerificationTarget(val environment: Environment, val effect: VerificationEffect) : java.io.Serializable {
    init {
        require(environment.name.isNotBlank() && environment.name != "local") { "Remote verification needs a remote environment" }
        require(effect != VerificationEffect.NonProductionWrite || environment.name.lowercase() !in setOf("prod", "production")) {
            "A non-production verification write cannot target ${environment.name}"
        }
    }
}

@Serializable
sealed interface LoadSuite {
    val environmentFiles: List<String>
    val optionalEnvironmentFiles: List<String>
    val aliases: List<PackageScript>
    val coverage: Coverage?
    val environment: Map<String, String>
    val target: VerificationTarget?

    @Serializable
    data class Karate(
        val directory: String,
        val configuration: String,
        val tags: List<String> = emptyList(),
        override val environmentFiles: List<String> = emptyList(),
        override val optionalEnvironmentFiles: List<String> = emptyList(),
        override val aliases: List<PackageScript> = emptyList(),
        override val coverage: Coverage? = null,
        override val environment: Map<String, String> = emptyMap(),
        override val target: VerificationTarget? = null,
    ) : LoadSuite

    @Serializable
    data class K6(
        val script: String,
        override val environmentFiles: List<String> = emptyList(),
        override val optionalEnvironmentFiles: List<String> = emptyList(),
        override val aliases: List<PackageScript> = emptyList(),
        override val coverage: Coverage? = null,
        override val environment: Map<String, String> = emptyMap(),
        override val target: VerificationTarget? = null,
    ) : LoadSuite
}
