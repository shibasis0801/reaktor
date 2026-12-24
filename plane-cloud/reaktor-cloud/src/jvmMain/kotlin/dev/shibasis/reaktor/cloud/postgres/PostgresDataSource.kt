package dev.shibasis.reaktor.cloud.postgres

import org.postgresql.ds.PGSimpleDataSource

/**
 * How long each layer of one PostgreSQL call may take, cut from the caller's whole budget.
 *
 * The statement timeout used to equal the socket timeout, and both equalled the native operation's own deadline. Three
 * clocks raced. A slow statement could lose its socket at the instant the database was asked to cancel it, which
 * leaves the statement running on a pooled backend that Hyperdrive or a transaction pooler hands to the next client.
 * Or the outer deadline fired first and replaced the database's own error with a bare "timed out".
 *
 * Now the database is asked to cancel first, inside the caller's deadline by [DEADLINE_MARGIN_MILLIS], and the socket
 * outlives every statement timeout by [CANCEL_GRACE_SECONDS] so the cancel request has time to land.
 */
internal class PostgresBudget private constructor(
    private val timeoutMillis: Long,
    private val startedNanos: Long,
) {
    val connectSeconds: Int = CONNECT_SECONDS.coerceAtMost(wholeSeconds(timeoutMillis))
    val loginSeconds: Int = LOGIN_SECONDS.coerceAtMost(wholeSeconds(timeoutMillis))
    val socketSeconds: Int = wholeSeconds(timeoutMillis) + CANCEL_GRACE_SECONDS

    /** The timeout for a statement starting at [nowNanos]: what is left of the deadline, less the margin. */
    fun statementSeconds(nowNanos: Long = System.nanoTime()): Int {
        val remaining = timeoutMillis - (nowNanos - startedNanos) / 1_000_000
        return ((remaining - DEADLINE_MARGIN_MILLIS) / 1000).toInt().coerceIn(1, socketSeconds - CANCEL_GRACE_SECONDS)
    }

    fun inspectorSeconds(nowNanos: Long = System.nanoTime()): Int =
        INSPECTOR_SECONDS.coerceAtMost(statementSeconds(nowNanos))

    companion object {
        const val CONNECT_SECONDS = 5
        const val LOGIN_SECONDS = 10
        const val INSPECTOR_SECONDS = 5
        const val CANCEL_GRACE_SECONDS = 5
        const val DEADLINE_MARGIN_MILLIS = 2_000L

        fun of(timeoutMillis: Long, startedNanos: Long = System.nanoTime()): PostgresBudget {
            require(timeoutMillis > 0) { "PostgreSQL timeout must be positive" }
            return PostgresBudget(timeoutMillis, startedNanos)
        }

        private fun wholeSeconds(millis: Long): Int = ((millis + 999) / 1000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    }
}

/**
 * The one way this package opens a PostgreSQL connection.
 *
 * Hyperdrive, PgBouncer and the 6543 transaction pooler hand each transaction to whichever backend is free, so nothing
 * that outlives a transaction may be left on a backend:
 * - `prepareThreshold = 0` keeps every statement unnamed. A named server-side statement lives on one backend and the
 *   next transaction may land on another, where it either does not exist or already does.
 * - `readOnlyMode = transaction` makes read-only a `BEGIN READ ONLY` per transaction. The alternative,
 *   `SET SESSION CHARACTERISTICS`, is a session setting, and a session setting stays on a pooled backend for whichever
 *   client gets it next.
 * - `assumeMinServerVersion` puts `application_name` and `extra_float_digits` in the startup packet. Without it the
 *   driver sends both as session `SET` statements right after connecting.
 *
 * Reads and writes both open through here, so the guarantees cannot drift between them.
 */
internal fun PostgresConnectionSpec.dataSource(
    connectHost: String,
    connectPort: Int,
    budget: PostgresBudget,
    application: String,
): PGSimpleDataSource {
    val spec = this
    return PGSimpleDataSource().apply {
        serverNames = arrayOf(connectHost)
        portNumbers = intArrayOf(connectPort)
        databaseName = spec.database
        user = spec.user
        password = spec.credential.reveal()
        sslMode = spec.sslMode
        connectTimeout = budget.connectSeconds
        loginTimeout = budget.loginSeconds
        socketTimeout = budget.socketSeconds
        prepareThreshold = 0
        readOnlyMode = READ_ONLY_PER_TRANSACTION
        assumeMinServerVersion = STARTUP_PARAMETER_SERVER_VERSION
        tcpKeepAlive = true
        applicationName = application
    }
}

internal const val READ_ONLY_PER_TRANSACTION = "transaction"

/** The oldest server that takes `application_name` and `extra_float_digits` as startup parameters. */
internal const val STARTUP_PARAMETER_SERVER_VERSION = "9.0"
