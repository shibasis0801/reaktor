package dev.shibasis.reaktor.cloud.postgres

import org.postgresql.ds.PGSimpleDataSource
import java.security.MessageDigest
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps a Postgres connection alive between the reads of one investigation.
 *
 * A directory read in the Auth workspace is several queries — users, then roles, then sessions —
 * issued one after another against the same database. Each opened its own connection, so each paid
 * a TCP round trip, a TLS handshake and a SCRAM exchange to a database that is not in this
 * building. Six reads meant six handshakes, serially, before the pane could draw. Reusing the
 * connection the previous read already authenticated removes all but the first.
 *
 * **Deliberately reuse rather than a pool.** The access pattern is sequential inside one session,
 * so there is no queue to manage and no concurrency to bound: a caller that arrives while the
 * connection is busy simply gets a fresh one, which is the behaviour it had before this existed.
 * That removes the part of a pool that is hard to get right and keeps the part that pays.
 *
 * **What it does not change.** The borrowed connection is handed back in exactly the state a new
 * one arrives in — read-only, autocommit off, no transaction in flight — and every caller still
 * runs its own role-privilege check against it. Reuse changes how often credentials are exchanged,
 * never what is verified before a statement runs.
 *
 * **Isolation between environments.** The key is a digest over every connection field including
 * the password, so development and production never share a connection, and rotating a credential
 * strands the old entry rather than reusing it.
 */
internal object PostgresConnectionReuse {

    private class Entry(
        val connection: Connection,
        val resources: AutoCloseable?,
        var lastUsedNanos: Long,
        var inUse: Boolean,
    ) {
        fun closeQuietly() {
            runCatching { connection.close() }
            runCatching { resources?.close() }
        }
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    /**
     * Runs [body] against a connection opened via [open], reusing an idle one where possible.
     *
     * The connection (and any tunnel resource paired with it) is never handed to the caller's
     * session for ownership: closing it is this object's job, because a session that closed it
     * would take the reuse with it.
     */
    fun <T> withConnection(
        identity: String,
        open: () -> Pair<Connection, AutoCloseable?>,
        body: (Connection) -> T,
    ): T {
        evictIdle()
        val reused = claim(identity)
        val (connection, resources) = if (reused != null) {
            reused to null
        } else {
            val (fresh, res) = open()
            try {
                fresh.isReadOnly = true
                fresh.autoCommit = false
                fresh to res
            } catch (failure: Throwable) {
                runCatching { fresh.close() }
                runCatching { res?.close() }
                throw failure
            }
        }
        var healthy = true
        try {
            return body(connection)
        } catch (failure: Throwable) {
            // A connection that failed mid-statement may be in an unknown protocol state. Never
            // offer it to the next read.
            healthy = false
            throw failure
        } finally {
            release(identity, connection, resources, healthy)
        }
    }

    fun <T> withConnection(identity: String, dataSource: PGSimpleDataSource, body: (Connection) -> T): T =
        withConnection(identity, { dataSource.connection to null }, body)

    /** A stable, non-reversible name for one set of credentials. */
    fun identityOf(
        host: String,
        port: Int,
        database: String,
        user: String,
        password: String,
        sslMode: String,
        tunnelKey: String = "",
    ): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$host $port $database $user $password $sslMode $tunnelKey".toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** Closes every held connection. For shutdown, and for a caller that wants a clean slate. */
    fun closeAll() {
        entries.keys.toList().forEach { key ->
            entries.remove(key)?.closeQuietly()
        }
    }

    fun heldConnections(): Int = entries.size

    private fun claim(identity: String): Connection? {
        val entry = entries[identity] ?: return null
        synchronized(entry) {
            if (entry.inUse) return null
            val connection = entry.connection
            val usable = runCatching {
                !connection.isClosed && connection.isValid(VALIDATION_TIMEOUT_SECONDS)
            }.getOrDefault(false)
            if (!usable) {
                entries.remove(identity, entry)
                entry.closeQuietly()
                return null
            }
            // Whatever the last read left open is not this read's business.
            runCatching { connection.rollback() }
            entry.inUse = true
            return connection
        }
    }

    private fun release(identity: String, connection: Connection, resources: AutoCloseable?, healthy: Boolean) {
        val existing = entries[identity]
        if (existing != null && existing.connection === connection) {
            synchronized(existing) {
                existing.inUse = false
                existing.lastUsedNanos = System.nanoTime()
            }
            if (!healthy) {
                entries.remove(identity, existing)
                existing.closeQuietly()
            }
            return
        }
        // A fresh connection. Keep it only if nothing is already held for this identity and the
        // read left it healthy; otherwise close it now rather than accumulating sockets.
        runCatching { connection.rollback() }
        if (!healthy || entries.size >= MAX_HELD_CONNECTIONS) {
            runCatching { connection.close() }
            runCatching { resources?.close() }
            return
        }
        val entry = Entry(connection, resources, System.nanoTime(), inUse = false)
        if (entries.putIfAbsent(identity, entry) != null) entry.closeQuietly()
    }

    private fun evictIdle() {
        val now = System.nanoTime()
        entries.forEach { (identity, entry) ->
            val expired = synchronized(entry) {
                !entry.inUse && now - entry.lastUsedNanos > IDLE_NANOS
            }
            if (expired && entries.remove(identity, entry)) entry.closeQuietly()
        }
    }

    /**
     * Thirty seconds. Long enough to cover the reads of one interaction, short enough that a
     * desktop left open overnight is not holding an authenticated session to production.
     */
    private val IDLE_NANOS = 30_000_000_000L
    private const val MAX_HELD_CONNECTIONS = 4
    private const val VALIDATION_TIMEOUT_SECONDS = 2
}
