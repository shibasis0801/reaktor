package dev.shibasis.reaktor.tooling.database

import dev.shibasis.reaktor.cloud.postgres.PostgresConnectionSpec

/**
 * The PostgreSQL slice of a native request's environment.
 *
 * One planned environment serves every adapter. It carries the child search path, the selected deployment
 * environment and the credentials of whichever engine the plan names. The connection spec refuses any map holding
 * more than its own keys, so passing the whole request through failed every Postgres read, and every Auth
 * directory and credential read built on one, about a millisecond in and before a socket opened.
 *
 * Only the keys the spec reads cross into it. A whole process environment is still refused: a planned request never
 * carries the keys only a process has, so their presence means `System.getenv()` reached this adapter.
 */
object PostgresNativeEnvironment {
    fun connection(environment: Map<String, String>): PostgresConnectionSpec {
        val ambient = environment.keys.filter(PostgresConnectionSpec.PROCESS_ENVIRONMENT_KEYS::contains)
        require(ambient.isEmpty()) {
            "Ambient OS environment maps are forbidden; pass the request's planned PostgreSQL credentials " +
                "(found ${ambient.sorted().joinToString()})"
        }
        val scoped = environment.filterKeys(PostgresConnectionSpec.SCOPED_KEYS::contains)
        return PostgresConnectionSpec.fromScopedMap(scoped)
    }
}
