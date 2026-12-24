package dev.shibasis.reaktor.db.core

import app.cash.sqldelight.Query
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.ConnectionManager.Transaction
import app.cash.sqldelight.driver.jdbc.JdbcDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.sql.Types
import java.util.Properties

/**
 * Per-connection bounded LRU cache of JDBC [PreparedStatement] instances.
 *
 * Uses borrow/release semantics so nested or re-entrant execution of the same SQL on a single
 * connection never collides on an active [ResultSet]. Parameters and warnings are cleared before
 * returning a statement to the pool, statements beyond [maxEntries] are evicted least-recently-used
 * and closed, and DDL/transaction/PRAGMA statements bypass the cache.
 */
class PreparedStatementCache(
    val maxEntries: Int = DefaultMaxCachedStatements,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val entries = LinkedHashMap<String, PreparedStatement>(16, 0.75f, true)
    private var closed = false

    @Volatile
    var hits: Long = 0L
        private set

    @Volatile
    var misses: Long = 0L
        private set

    @Volatile
    var evictions: Long = 0L
        private set

    val size: Int
        @Synchronized get() = entries.size

    @Synchronized
    fun borrow(connection: Connection, sql: String): PreparedStatement {
        if (closed || !isCacheableSql(sql)) {
            misses++
            return connection.prepareStatement(sql)
        }
        val cached = entries.remove(sql)
        if (cached != null) {
            if (!isClosedQuietly(cached)) {
                hits++
                return cached
            }
            closeQuietly(cached)
        }
        misses++
        return connection.prepareStatement(sql)
    }

    @Synchronized
    fun release(sql: String, statement: PreparedStatement, reusable: Boolean = true) {
        if (!reusable || closed || !isCacheableSql(sql) || isClosedQuietly(statement)) {
            closeQuietly(statement)
            return
        }
        try {
            statement.clearParameters()
            statement.clearWarnings()
        } catch (_: SQLException) {
            closeQuietly(statement)
            return
        }
        if (entries.containsKey(sql)) {
            closeQuietly(statement)
            return
        }
        entries[sql] = statement
        while (entries.size > maxEntries) {
            val iterator = entries.entries.iterator()
            val eldest = iterator.next()
            iterator.remove()
            evictions++
            closeQuietly(eldest.value)
        }
    }

    @Synchronized
    fun closeAll() {
        closed = true
        if (entries.isEmpty()) return
        val toClose = entries.values.toList()
        entries.clear()
        toClose.forEach(::closeQuietly)
    }

    companion object {
        const val DefaultMaxCachedStatements: Int = 64

        fun isCacheableSql(sql: String): Boolean {
            var index = 0
            val length = sql.length
            while (index < length && sql[index].isWhitespace()) index++
            if (index >= length) return false
            return startsWithKeyword(sql, index, "SELECT") ||
                startsWithKeyword(sql, index, "INSERT") ||
                startsWithKeyword(sql, index, "UPDATE") ||
                startsWithKeyword(sql, index, "DELETE") ||
                startsWithKeyword(sql, index, "REPLACE") ||
                startsWithKeyword(sql, index, "WITH")
        }

        private fun startsWithKeyword(sql: String, offset: Int, keyword: String): Boolean {
            val end = offset + keyword.length
            if (end > sql.length) return false
            if (!sql.regionMatches(offset, keyword, 0, keyword.length, ignoreCase = true)) return false
            return end == sql.length || sql[end].isWhitespace() || sql[end] == '('
        }
    }
}

/**
 * JDBC [Connection] wrapper adding bounded per-connection LRU [PreparedStatement] caching.
 *
 * Statements requesting generated keys or non-default result-set modes bypass the cache so mode
 * state never leaks across callers. Closing the connection closes every cached statement first.
 */
class CachingConnection(
    private val delegate: Connection,
    maxCachedStatements: Int = PreparedStatementCache.DefaultMaxCachedStatements,
) : Connection by delegate {
    val statementCache: PreparedStatementCache = PreparedStatementCache(maxCachedStatements)

    override fun prepareStatement(sql: String?): PreparedStatement {
        if (sql == null || !PreparedStatementCache.isCacheableSql(sql)) return delegate.prepareStatement(sql)
        return PooledPreparedStatement(sql, statementCache.borrow(delegate, sql), statementCache)
    }

    override fun prepareStatement(sql: String?, autoGeneratedKeys: Int): PreparedStatement {
        if (sql != null && autoGeneratedKeys == Statement.NO_GENERATED_KEYS &&
            PreparedStatementCache.isCacheableSql(sql)
        ) {
            return PooledPreparedStatement(sql, statementCache.borrow(delegate, sql), statementCache)
        }
        return delegate.prepareStatement(sql, autoGeneratedKeys)
    }

    override fun prepareStatement(sql: String?, resultSetType: Int, resultSetConcurrency: Int): PreparedStatement {
        if (sql != null &&
            resultSetType == ResultSet.TYPE_FORWARD_ONLY &&
            resultSetConcurrency == ResultSet.CONCUR_READ_ONLY &&
            PreparedStatementCache.isCacheableSql(sql)
        ) {
            return PooledPreparedStatement(sql, statementCache.borrow(delegate, sql), statementCache)
        }
        return delegate.prepareStatement(sql, resultSetType, resultSetConcurrency)
    }

    override fun prepareStatement(
        sql: String?,
        resultSetType: Int,
        resultSetConcurrency: Int,
        resultSetHoldability: Int,
    ): PreparedStatement = delegate.prepareStatement(sql, resultSetType, resultSetConcurrency, resultSetHoldability)

    override fun prepareStatement(sql: String?, columnIndexes: IntArray?): PreparedStatement =
        delegate.prepareStatement(sql, columnIndexes)

    override fun prepareStatement(sql: String?, columnNames: Array<out String>?): PreparedStatement =
        delegate.prepareStatement(sql, columnNames)

    override fun close() {
        try {
            statementCache.closeAll()
        } finally {
            delegate.close()
        }
    }
}

private class PooledPreparedStatement(
    private val sql: String,
    private val delegate: PreparedStatement,
    private val cache: PreparedStatementCache,
) : PreparedStatement by delegate {
    private var released = false
    private var poisoned = false
    private var activeResultSet: ResultSet? = null

    override fun executeQuery(): ResultSet {
        checkOpen()
        return try {
            delegate.executeQuery().also { activeResultSet = it }
        } catch (error: Throwable) {
            poisoned = true
            throw error
        }
    }

    override fun execute(): Boolean {
        checkOpen()
        return try {
            delegate.execute()
        } catch (error: Throwable) {
            poisoned = true
            throw error
        }
    }

    override fun executeUpdate(): Int {
        checkOpen()
        return try {
            delegate.executeUpdate()
        } catch (error: Throwable) {
            poisoned = true
            throw error
        }
    }

    override fun executeLargeUpdate(): Long {
        checkOpen()
        return try {
            delegate.executeLargeUpdate()
        } catch (error: Throwable) {
            poisoned = true
            throw error
        }
    }

    override fun executeBatch(): IntArray {
        checkOpen()
        return try {
            delegate.executeBatch()
        } catch (error: Throwable) {
            poisoned = true
            throw error
        }
    }

    override fun executeLargeBatch(): LongArray {
        checkOpen()
        return try {
            delegate.executeLargeBatch()
        } catch (error: Throwable) {
            poisoned = true
            throw error
        }
    }

    override fun isClosed(): Boolean = released || delegate.isClosed

    override fun close() {
        if (released) return
        released = true
        val rs = activeResultSet
        activeResultSet = null
        if (rs != null) {
            try {
                if (!rs.isClosed) rs.close()
            } catch (_: SQLException) {
                poisoned = true
            }
        }
        cache.release(sql, delegate, reusable = !poisoned)
    }

    private fun checkOpen() {
        if (released) throw SQLException("Statement is closed")
    }
}

/**
 * SQLDelight [SqlDriver] for SQLite on JVM that maintains a small bounded pool of persistent
 * connections (one shared connection for in-memory URLs, at most [maxConnections] pooled
 * connections for file-backed URLs), each with a bounded LRU [PreparedStatementCache] and a
 * direct, allocation-free [SqlCursor] adapter.
 */
class CachingSqliteDriver(
    private val url: String,
    private val properties: Properties = Properties(),
    private val maxCachedStatements: Int = PreparedStatementCache.DefaultMaxCachedStatements,
    private val maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
) : JdbcDriver() {
    init {
        require(maxConnections > 0) { "maxConnections must be positive" }
    }

    private class Slot(
        val connection: Connection,
        val cache: PreparedStatementCache,
    ) {
        fun close() {
            synchronized(this) {
                try {
                    cache.closeAll()
                } finally {
                    closeQuietly(connection)
                }
            }
        }
    }

    private class PinnedSlot(
        val slot: Slot,
        var depth: Int,
    )

    private sealed interface PoolAcquire {
        data class Ready(val slot: Slot) : PoolAcquire
        data class Evicted(val slot: Slot) : PoolAcquire
        data object Create : PoolAcquire
        data object Wait : PoolAcquire
    }

    private val inMemory = isInMemorySqliteUrl(url)
    private val readOnlyUrl = isReadOnlySqliteUrl(url)
    private val busyTimeoutMillis = parsePositiveInt(properties["busy_timeout"], DEFAULT_BUSY_TIMEOUT_MILLIS)
    private val poolWaitTimeoutMillis = maxOf(DEFAULT_POOL_WAIT_TIMEOUT_MILLIS, busyTimeoutMillis.toLong())
    private val listeners = linkedMapOf<String, MutableSet<Query.Listener>>()
    private val poolLock = Object()
    private val allSlots = linkedSetOf<Slot>()
    private val idleSlots = ArrayDeque<Slot>()
    private var creatingSlots = 0
    private val pinnedSlots = ThreadLocal<PinnedSlot>()
    private val threadTransactions = ThreadLocal<Transaction>()

    @Volatile
    private var sharedTransaction: Transaction? = null

    @Volatile
    private var closed = false
    private val sharedSlot: Slot? = if (inMemory) openSingleSlot() else null

    private fun openSingleSlot(): Slot {
        val slot = connectSlot()
        val registered = synchronized(poolLock) {
            if (closed) false else allSlots.add(slot).let { true }
        }
        if (!registered) {
            slot.close()
            throw SQLException("SQLite driver is closed")
        }
        return slot
    }

    private fun connectSlot(): Slot {
        val connection = DriverManager.getConnection(url, properties)
        configure(connection)
        return Slot(connection, PreparedStatementCache(maxCachedStatements))
    }

    private fun configure(connection: Connection) {
        try {
            val readOnly = readOnlyUrl || connection.isReadOnly
            val journalMode = parsePragmaIdentifier(properties["journal_mode"], VALID_JOURNAL_MODES, "WAL")
            val synchronous = parsePragmaIdentifier(properties["synchronous"], VALID_SYNCHRONOUS_MODES, "NORMAL")
            val journalSizeLimit = parseLongProperty(properties["journal_size_limit"], DEFAULT_JOURNAL_SIZE_LIMIT)
            val cacheSize = parseIntProperty(properties["cache_size"])
            val tempStore = parsePragmaIdentifierOrNull(properties["temp_store"], VALID_TEMP_STORE_MODES)
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout=$busyTimeoutMillis")
                if (!readOnly) {
                    statement.execute("PRAGMA journal_mode=$journalMode")
                    statement.execute("PRAGMA synchronous=$synchronous")
                    statement.execute("PRAGMA journal_size_limit=$journalSizeLimit")
                }
                if (cacheSize != null) {
                    statement.execute("PRAGMA cache_size=$cacheSize")
                }
                if (tempStore != null) {
                    statement.execute("PRAGMA temp_store=$tempStore")
                }
            }
        } catch (failure: SQLException) {
            connection.close()
            throw failure
        }
    }

    private fun borrowSlot(): Slot {
        sharedSlot?.let { return it }
        pinnedSlots.get()?.let { pinned ->
            if (!closed && !isClosedQuietly(pinned.slot.connection)) return pinned.slot
        }
        val deadlineNanos = System.nanoTime() + poolWaitTimeoutMillis * 1_000_000L
        while (true) {
            when (val step = pollPool(deadlineNanos)) {
                is PoolAcquire.Ready -> return step.slot
                is PoolAcquire.Evicted -> step.slot.close()
                PoolAcquire.Create -> return createPooledSlot()
                PoolAcquire.Wait -> Unit
            }
        }
    }

    private fun pollPool(deadlineNanos: Long): PoolAcquire = synchronized(poolLock) {
        if (closed) throw SQLException("SQLite driver is closed")
        val candidate = idleSlots.removeFirstOrNull()
        when {
            candidate != null && !isClosedQuietly(candidate.connection) -> PoolAcquire.Ready(candidate)

            candidate != null -> {
                allSlots.remove(candidate)
                PoolAcquire.Evicted(candidate)
            }

            allSlots.size + creatingSlots < maxConnections -> {
                creatingSlots++
                PoolAcquire.Create
            }

            else -> {
                waitForPool(deadlineNanos)
                PoolAcquire.Wait
            }
        }
    }

    private fun waitForPool(deadlineNanos: Long) {
        val remainingMillis = (deadlineNanos - System.nanoTime()) / 1_000_000L
        if (remainingMillis <= 0L) {
            throw SQLException(
                "Timed out after ${poolWaitTimeoutMillis}ms waiting for a SQLite connection (maxConnections=$maxConnections)",
            )
        }
        try {
            poolLock.wait(minOf(remainingMillis, POOL_WAIT_SLICE_MILLIS))
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SQLException("Interrupted while waiting for a SQLite connection", interrupted)
        }
    }

    private fun createPooledSlot(): Slot {
        var created: Slot? = null
        try {
            created = connectSlot()
        } finally {
            if (created == null) {
                synchronized(poolLock) {
                    creatingSlots--
                    poolLock.notifyAll()
                }
            }
        }
        val registered = synchronized(poolLock) {
            creatingSlots--
            if (closed) {
                poolLock.notifyAll()
                false
            } else {
                allSlots.add(created)
                true
            }
        }
        if (!registered) {
            created.close()
            throw SQLException("SQLite driver is closed")
        }
        return created
    }

    private fun releaseSlot(slot: Slot) {
        if (sharedSlot != null || pinnedSlots.get()?.slot === slot) return
        val toClose = synchronized(poolLock) {
            if (closed || isClosedQuietly(slot.connection)) {
                allSlots.remove(slot)
                poolLock.notifyAll()
                slot
            } else {
                idleSlots.addFirst(slot)
                poolLock.notifyAll()
                null
            }
        }
        toClose?.close()
    }

    override var transaction: Transaction?
        get() = if (inMemory) sharedTransaction else threadTransactions.get()
        set(value) {
            if (inMemory) {
                sharedTransaction = value
            } else if (value == null) {
                threadTransactions.remove()
                val pinned = pinnedSlots.get()
                if (pinned != null && pinned.depth <= 0) {
                    pinnedSlots.remove()
                    releaseSlot(pinned.slot)
                }
            } else {
                threadTransactions.set(value)
            }
        }

    override fun getConnection(): Connection {
        sharedSlot?.let { return it.connection }
        val existing = pinnedSlots.get()
        if (existing != null && !closed && !isClosedQuietly(existing.slot.connection)) {
            existing.depth++
            return existing.slot.connection
        }
        val slot = borrowSlot()
        pinnedSlots.set(PinnedSlot(slot, 1))
        return slot.connection
    }

    override fun closeConnection(connection: Connection) {
        if (sharedSlot != null) return
        val pinned = pinnedSlots.get() ?: return
        if (pinned.slot.connection !== connection) return
        pinned.depth--
        if (pinned.depth <= 0 && threadTransactions.get() == null) {
            pinnedSlots.remove()
            releaseSlot(pinned.slot)
        }
    }

    override fun Connection.beginTransaction() {
        var started = false
        try {
            val sql = if (readOnlyUrl || isReadOnly) "BEGIN TRANSACTION" else "BEGIN IMMEDIATE"
            runTransactionSql(sql)
            started = true
        } finally {
            if (!started) closeConnection(this)
        }
    }

    override fun Connection.endTransaction() {
        try {
            runTransactionSql("END TRANSACTION")
        } finally {
            closeConnection(this)
        }
    }

    override fun Connection.rollbackTransaction() {
        try {
            runTransactionSql("ROLLBACK TRANSACTION")
        } finally {
            closeConnection(this)
        }
    }

    private fun Connection.runTransactionSql(sql: String) {
        val lock = sharedSlot
        if (lock != null) {
            synchronized(lock) { createStatement().use { it.execute(sql) } }
        } else {
            createStatement().use { it.execute(sql) }
        }
    }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> = withSlot { slot ->
        val statement = slot.cache.borrow(slot.connection, sql)
        var succeeded = false
        try {
            if (binders != null) DirectJdbcBinder(statement).binders()
            val affected = if (statement.execute()) {
                statement.resultSet?.close()
                0L
            } else {
                statement.updateCount.toLong()
            }
            succeeded = true
            QueryResult.Value(affected)
        } finally {
            slot.cache.release(sql, statement, reusable = succeeded)
        }
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> = withSlot { slot ->
        val statement = slot.cache.borrow(slot.connection, sql)
        var succeeded = false
        try {
            if (binders != null) DirectJdbcBinder(statement).binders()
            val result = statement.executeQuery().use { rs -> mapper(DirectJdbcCursor(rs)) }
            succeeded = true
            result
        } finally {
            slot.cache.release(sql, statement, reusable = succeeded)
        }
    }

    private inline fun <R> withSlot(block: (Slot) -> R): R {
        val pinned = pinnedSlots.get()
        val slot = sharedSlot ?: pinned?.slot ?: borrowSlot()
        val release = sharedSlot == null && pinned == null
        return try {
            synchronized(slot) { block(slot) }
        } finally {
            if (release) releaseSlot(slot)
        }
    }

    override fun addListener(vararg queryKeys: String, listener: Query.Listener) {
        synchronized(listeners) {
            for (key in queryKeys) {
                listeners.getOrPut(key) { linkedSetOf() }.add(listener)
            }
        }
    }

    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) {
        synchronized(listeners) {
            for (key in queryKeys) {
                listeners[key]?.remove(listener)
            }
        }
    }

    override fun notifyListeners(vararg queryKeys: String) {
        val toNotify = linkedSetOf<Query.Listener>()
        synchronized(listeners) {
            for (key in queryKeys) {
                listeners[key]?.let(toNotify::addAll)
            }
        }
        toNotify.forEach(Query.Listener::queryResultsChanged)
    }

    fun openConnectionCount(): Int = synchronized(poolLock) { allSlots.size }

    fun cacheHits(): Long = synchronized(poolLock) { allSlots.sumOf { it.cache.hits } }

    fun cacheMisses(): Long = synchronized(poolLock) { allSlots.sumOf { it.cache.misses } }

    fun cacheEvictions(): Long = synchronized(poolLock) { allSlots.sumOf { it.cache.evictions } }

    fun cachedStatementCount(): Int = synchronized(poolLock) { allSlots.sumOf { it.cache.size } }

    override fun close() {
        val slots = synchronized(poolLock) {
            closed = true
            val copy = allSlots.toList()
            allSlots.clear()
            idleSlots.clear()
            poolLock.notifyAll()
            copy
        }
        pinnedSlots.remove()
        threadTransactions.remove()
        sharedTransaction = null
        slots.forEach(Slot::close)
    }

    companion object {
        const val IN_MEMORY: String = JdbcSqliteDriver.IN_MEMORY
        const val DEFAULT_MAX_CONNECTIONS: Int = 4
        private const val DEFAULT_BUSY_TIMEOUT_MILLIS: Int = 5_000
        private const val DEFAULT_JOURNAL_SIZE_LIMIT: Long = 67_108_864L
        private const val DEFAULT_POOL_WAIT_TIMEOUT_MILLIS: Long = 30_000L
        private const val POOL_WAIT_SLICE_MILLIS: Long = 250L
        private val VALID_JOURNAL_MODES = setOf("DELETE", "TRUNCATE", "PERSIST", "MEMORY", "WAL", "OFF")
        private val VALID_SYNCHRONOUS_MODES = setOf("OFF", "NORMAL", "FULL", "EXTRA", "0", "1", "2", "3")
        private val VALID_TEMP_STORE_MODES = setOf("DEFAULT", "FILE", "MEMORY", "0", "1", "2")
    }
}

fun createCachingSqliteDriver(
    url: String,
    properties: Properties = Properties(),
    maxCachedStatements: Int = PreparedStatementCache.DefaultMaxCachedStatements,
    maxConnections: Int = CachingSqliteDriver.DEFAULT_MAX_CONNECTIONS,
): SqlDriver = CachingSqliteDriver(url, properties, maxCachedStatements, maxConnections)

private class DirectJdbcBinder(
    private val statement: PreparedStatement,
) : SqlPreparedStatement {
    override fun bindBytes(index: Int, bytes: ByteArray?) {
        statement.setBytes(index + 1, bytes)
    }

    override fun bindLong(index: Int, long: Long?) {
        if (long == null) statement.setNull(index + 1, Types.BIGINT) else statement.setLong(index + 1, long)
    }

    override fun bindDouble(index: Int, double: Double?) {
        if (double == null) statement.setNull(index + 1, Types.DOUBLE) else statement.setDouble(index + 1, double)
    }

    override fun bindString(index: Int, string: String?) {
        statement.setString(index + 1, string)
    }

    override fun bindBoolean(index: Int, boolean: Boolean?) {
        if (boolean == null) statement.setNull(index + 1, Types.BOOLEAN) else statement.setBoolean(index + 1, boolean)
    }
}

private class DirectJdbcCursor(
    private val resultSet: ResultSet,
) : SqlCursor {
    override fun getString(index: Int): String? = resultSet.getString(index + 1)

    override fun getBytes(index: Int): ByteArray? = resultSet.getBytes(index + 1)

    override fun getBoolean(index: Int): Boolean? {
        val value = resultSet.getBoolean(index + 1)
        return if (resultSet.wasNull()) null else value
    }

    override fun getLong(index: Int): Long? {
        val value = resultSet.getLong(index + 1)
        return if (resultSet.wasNull()) null else value
    }

    override fun getDouble(index: Int): Double? {
        val value = resultSet.getDouble(index + 1)
        return if (resultSet.wasNull()) null else value
    }

    override fun next(): QueryResult.Value<Boolean> = QueryResult.Value(resultSet.next())
}

private fun isInMemorySqliteUrl(url: String): Boolean {
    val path = url.substringBefore('?').substringAfter("jdbc:sqlite:")
    return path.isEmpty() ||
        path == ":memory:" ||
        path == "file::memory:" ||
        path.startsWith(":resource:") ||
        url.contains("mode=memory")
}

private fun isReadOnlySqliteUrl(url: String): Boolean = "mode=ro" in url.substringAfter('?', "")

private fun parsePositiveInt(raw: Any?, fallback: Int): Int =
    raw?.toString()?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: fallback

private fun parseIntProperty(raw: Any?): Int? =
    raw?.toString()?.trim()?.toIntOrNull()

private fun parseLongProperty(raw: Any?, fallback: Long): Long =
    raw?.toString()?.trim()?.toLongOrNull() ?: fallback

private fun parsePragmaIdentifier(raw: Any?, allowed: Set<String>, fallback: String): String =
    parsePragmaIdentifierOrNull(raw, allowed) ?: fallback

private fun parsePragmaIdentifierOrNull(raw: Any?, allowed: Set<String>): String? {
    val candidate = raw?.toString()?.trim()?.uppercase() ?: return null
    return candidate.takeIf { it in allowed }
}

private fun isClosedQuietly(statement: PreparedStatement): Boolean = try {
    statement.isClosed
} catch (_: SQLException) {
    true
}

private fun isClosedQuietly(connection: Connection): Boolean = try {
    connection.isClosed
} catch (_: SQLException) {
    true
}

private fun closeQuietly(statement: PreparedStatement) {
    try {
        statement.close()
    } catch (_: SQLException) {
        // Best-effort cleanup on eviction or close.
    }
}

private fun closeQuietly(connection: Connection) {
    try {
        connection.close()
    } catch (_: SQLException) {
        // Best-effort cleanup on driver close.
    }
}
