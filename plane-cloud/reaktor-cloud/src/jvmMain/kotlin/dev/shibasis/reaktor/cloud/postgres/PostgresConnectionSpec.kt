package dev.shibasis.reaktor.cloud.postgres

/**
 * Redacting credential holder whose [toString] never reveals the wrapped secret value.
 */
class MaskedCredential(private val value: String) {
    init {
        require(value.isNotBlank()) { "Database credential must be non-blank" }
    }

    fun reveal(): String = value

    override fun toString(): String = REDACTED

    override fun equals(other: Any?): Boolean =
        other is MaskedCredential && value == other.value

    override fun hashCode(): Int = value.hashCode()

    companion object {
        const val REDACTED: String = "[REDACTED]"
    }
}

/**
 * Typed PostgreSQL connection descriptor that replaces ambient `PGPASSWORD` environment maps.
 */
data class PostgresConnectionSpec(
    val host: String,
    val port: Int,
    val database: String,
    val user: String,
    val credential: MaskedCredential,
    val sslMode: String = "require",
    val inspectorPolicy: String? = null,
    val stripPoolerRoleSuffix: Boolean = host.endsWith(".pooler.supabase.com"),
) {
    init {
        require(host.isNotBlank()) { "PostgreSQL host must be non-blank" }
        require(port in 1..65_535) { "PostgreSQL port out of range: $port" }
        require(database.isNotBlank()) { "PostgreSQL database must be non-blank" }
        require(user.isNotBlank()) { "PostgreSQL user must be non-blank" }
        require(sslMode in ALLOWED_SSL_MODES) { "Unsupported PostgreSQL sslMode '$sslMode'" }
    }

    override fun toString(): String =
        "PostgresConnectionSpec(host=$host, port=$port, database=$database, user=$user, " +
            "credential=${MaskedCredential.REDACTED}, sslMode=$sslMode)"

    companion object {
        private val ALLOWED_SSL_MODES = setOf("disable", "allow", "prefer", "require", "verify-ca", "verify-full")

        /** Every key [fromScopedMap] reads. A caller holding a wider map takes exactly these from it. */
        val SCOPED_KEYS: Set<String> = setOf(
            "PGHOST",
            "PGPORT",
            "PGDATABASE",
            "PGUSER",
            "PGPASSWORD",
            "PGSSLMODE",
            "REAKTOR_PG_INSPECTOR_POLICY",
        )

        /**
         * Keys only a whole process environment carries. A planned request environment holds a search path but never
         * these, so finding one means `System.getenv()` was handed over.
         */
        val PROCESS_ENVIRONMENT_KEYS: Set<String> = setOf(
            "HOME",
            "SHELL",
            "PWD",
            "USER",
            "LOGNAME",
            "TMPDIR",
            "JAVA_HOME",
            "TERM",
        )

        private val AMBIENT_ENV_MARKERS = PROCESS_ENVIRONMENT_KEYS + "PATH"

        /**
         * Builds a [PostgresConnectionSpec] from a tightly scoped key/value map while refusing
         * ambient process environment maps (e.g. `System.getenv()`).
         */
        fun fromScopedMap(scoped: Map<String, String>): PostgresConnectionSpec {
            require(scoped.keys.none { it in AMBIENT_ENV_MARKERS }) {
                "Ambient OS environment maps are forbidden; pass explicit scoped PostgreSQL credentials"
            }
            val unexpected = scoped.keys.filterNot { it in SCOPED_KEYS }
            require(unexpected.isEmpty()) {
                "Unexpected keys in PostgreSQL connection map: ${unexpected.sorted().joinToString()}"
            }
            fun required(key: String): String =
                requireNotNull(scoped[key]?.takeIf(String::isNotBlank)) { "Missing PostgreSQL connection field $key" }
            val port = requireNotNull(required("PGPORT").toIntOrNull()) { "Invalid PostgreSQL port" }
            return PostgresConnectionSpec(
                host = required("PGHOST"),
                port = port,
                database = required("PGDATABASE"),
                user = required("PGUSER"),
                credential = MaskedCredential(required("PGPASSWORD")),
                sslMode = scoped["PGSSLMODE"]?.takeIf(String::isNotBlank) ?: "require",
                inspectorPolicy = scoped["REAKTOR_PG_INSPECTOR_POLICY"]?.takeIf(String::isNotBlank),
            )
        }
    }
}
