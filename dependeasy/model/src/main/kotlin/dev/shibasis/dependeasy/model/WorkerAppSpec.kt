package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.testing.VerificationTarget

data class WorkerContractTests(
    val configuration: String,
    val environmentFiles: Map<Environment, String> = emptyMap(),
    val environment: Map<Environment, Map<String, String>> = emptyMap(),
    val optionalEnvironmentFiles: List<String> = emptyList(),
    val testsDirectory: String = "tests",
    val target: VerificationTarget? = null,
)

enum class WorkerContract { Auth, Smoke, Behaviour, Public }
