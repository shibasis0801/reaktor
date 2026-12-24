package dev.shibasis.reaktor.core.config

/**
 * Validated environment reader aggregating every missing or malformed variable into one error.
 *
 * Construct once at process or worker startup so downstream code receives typed configuration
 * instead of scattering raw `env["..."]` lookups.
 */
class EnvReader(
    private val lookup: (String) -> String?,
) {
    private val errors = mutableListOf<String>()

    fun requiredString(name: String): String {
        val value = lookup(name)?.trim().orEmpty()
        if (value.isEmpty()) {
            errors += "Missing required environment variable '$name'"
        }
        return value
    }

    fun optionalString(name: String, default: String = ""): String =
        lookup(name)?.trim()?.takeIf(String::isNotEmpty) ?: default

    fun optionalInt(name: String, default: Int): Int {
        val raw = lookup(name)?.trim()?.takeIf(String::isNotEmpty) ?: return default
        val parsed = raw.toIntOrNull()
        if (parsed == null) {
            errors += "Environment variable '$name' must be an integer, got '$raw'"
            return default
        }
        return parsed
    }

    fun requiredInt(name: String): Int {
        val raw = requiredString(name)
        if (raw.isEmpty()) return 0
        val parsed = raw.toIntOrNull()
        if (parsed == null) {
            errors += "Environment variable '$name' must be an integer, got '$raw'"
            return 0
        }
        return parsed
    }

    fun optionalBoolean(name: String, default: Boolean = false): Boolean {
        val raw = lookup(name)?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return default
        return when (raw) {
            "1", "true", "yes", "on" -> true

            "0", "false", "no", "off" -> false

            else -> {
                errors += "Environment variable '$name' must be a boolean, got '$raw'"
                default
            }
        }
    }

    fun assertValid() {
        require(errors.isEmpty()) {
            "Invalid environment configuration:\n" + errors.joinToString("\n") { " - $it" }
        }
    }

    companion object {
        fun fromMap(values: Map<String, String?>): EnvReader = EnvReader(values::get)
    }
}

/** Parses and validates a typed configuration object [T] from [source] in a single pass. */
inline fun <T> parseEnvConfig(
    source: Map<String, String?>,
    build: EnvReader.() -> T,
): T {
    val reader = EnvReader.fromMap(source)
    val config = reader.build()
    reader.assertValid()
    return config
}
