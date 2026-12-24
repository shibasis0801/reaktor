package dev.shibasis.dependeasy.model.migrations

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.DeployReceipt
import dev.shibasis.dependeasy.model.Environment
import dev.shibasis.dependeasy.model.ExternalFolders
import dev.shibasis.dependeasy.model.NodeId
import dev.shibasis.dependeasy.model.Postgres
import dev.shibasis.dependeasy.model.ReceiptStatus
import dev.shibasis.dependeasy.model.ServiceRef
import dev.shibasis.dependeasy.model.WorkspaceInfrastructure
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import kotlinx.serialization.encodeToString
import java.io.File
import java.sql.Connection

object MigrationKernel {
    private const val LockKey = "1684369509, 1835624306"
    private const val SessionModeRequired = "No-transaction migrations require a direct or session-mode database connection"
    private const val UnlockFailed = "Failed to release database migration advisory lock"

    private class SafeMigrationFailure(message: String) : IllegalStateException(message)

    fun plan(spec: MigrationSpec, root: File, gitSha: String, runner: String, connection: Connection): MigrationPlan = try {
        connection.use {
            it.isReadOnly = true
            it.autoCommit = false
            val files = files(spec, root)
            val applied = ledger(it)
            requireNoDrift(files, applied)
            it.rollback()
            MigrationPlan(spec, files, applied, files.filter { file -> applied.none { row -> row.version == file.version } }.map { file -> file.version }, gitSha, runner)
        }
    } catch (_: Exception) { error("Cannot plan database migrations; database details withheld") }

    fun apply(plan: MigrationPlan, root: File, run: String, connection: Connection, record: (DeployReceipt) -> Unit): DeployReceipt {
        val started = System.currentTimeMillis()
        var head = plan.applied.lastOrNull()?.let { "${it.version}:${it.checksum}" }
        fun receipt(status: ReceiptStatus, failureMessage: String? = null) = DeployReceipt(plan.spec.node, plan.spec.environment, ServiceRef(plan.spec.node.name),
            run, "migrations-apply", plan.gitSha, plan.runner, BuildModelReader.digest(BuildModelReader.json.encodeToString(plan)),
            BuildModelReader.digest(BuildModelReader.json.encodeToString(plan.files)), head, null, status,
            if (status == ReceiptStatus.Succeeded) "ledger-verified" else "migrations", started, System.currentTimeMillis(),
            failure = if (status == ReceiptStatus.Failed) (failureMessage ?: "Database migration failed; database details withheld") else null)
        try {
            connection.use { db ->
                require(files(plan.spec, root) == plan.files)
                val plannedPending = plan.files.filter { it.version in plan.pending }
                require(plannedPending.map { it.version } == plan.pending)
                val plannedSql = plannedPending.associate { file ->
                    val sql = root.resolve(file.path).readText()
                    require(BuildModelReader.digest(sql) == file.checksum)
                    file.version to sql
                }
                val requiresSessionLock = plannedPending.any { runsWithoutTransaction(plannedSql.getValue(it.version)) }
                if (!requiresSessionLock) {
                    db.isReadOnly = false
                    db.autoCommit = false
                    try {
                        db.createStatement().use { it.execute("SELECT pg_advisory_xact_lock($LockKey)") }
                        val applied = ledger(db)
                        require(applied == plan.applied)
                        requireNoDrift(plan.files, applied)
                        val pending = plan.files.filter { file -> applied.none { it.version == file.version } }
                        require(pending.map { it.version } == plan.pending)
                        if (pending.isNotEmpty()) {
                            ensureLedgerTable(db)
                            pending.forEach { file ->
                                val sql = plannedSql.getValue(file.version)
                                require(!runsWithoutTransaction(sql))
                                db.createStatement().use { it.execute(sql) }
                                recordApplied(db, file)
                            }
                        }
                        val updated = ledger(db)
                        require(updated == (applied + pending.map { AppliedMigration(it.version, it.name, it.checksum) }).sortedBy { it.version })
                        db.commit()
                        head = ledgerHead(updated)
                    } catch (failure: Exception) {
                        db.rollback()
                        throw failure
                    }
                } else {
                    db.isReadOnly = false
                    if (!db.autoCommit) {
                        db.rollback()
                        db.autoCommit = true
                    }
                    val pinnedPid = backendPid(db)
                    if (backendPid(db) != pinnedPid) throw SafeMigrationFailure(SessionModeRequired)
                    db.createStatement().use { it.execute("SELECT pg_advisory_lock($LockKey)") }
                    var bodyFailure: Throwable? = null
                    try {
                        if (backendPid(db) != pinnedPid) throw SafeMigrationFailure(SessionModeRequired)
                        db.autoCommit = false
                        val applied = ledger(db)
                        require(applied == plan.applied)
                        requireNoDrift(plan.files, applied)
                        val pending = plan.files.filter { file -> applied.none { it.version == file.version } }
                        require(pending.map { it.version } == plan.pending)
                        val expected = applied.toMutableList()
                        if (pending.isNotEmpty()) {
                            ensureLedgerTable(db)
                            pending.forEach { file ->
                                val sql = plannedSql.getValue(file.version)
                                val autocommit = runsWithoutTransaction(sql)
                                if (autocommit) {
                                    db.commit()
                                    head = ledgerHead(expected)
                                    db.autoCommit = true
                                    if (backendPid(db) != pinnedPid) throw SafeMigrationFailure(SessionModeRequired)
                                }
                                db.createStatement().use { statement ->
                                    if (autocommit) {
                                        postgresStatements(sql) {
                                            statement.executeQuery("SHOW standard_conforming_strings").use { result ->
                                                result.next() && result.getString(1) == "on"
                                            }
                                        }.forEach { statement.execute(it) }
                                    } else {
                                        statement.execute(sql)
                                    }
                                }
                                recordApplied(db, file)
                                expected.add(AppliedMigration(file.version, file.name, file.checksum))
                                if (autocommit) {
                                    head = ledgerHead(expected)
                                    if (backendPid(db) != pinnedPid) throw SafeMigrationFailure(SessionModeRequired)
                                    db.autoCommit = false
                                }
                            }
                        }
                        val updated = ledger(db)
                        require(updated == expected.sortedBy { it.version })
                        db.commit()
                        head = ledgerHead(updated)
                    } catch (failure: Throwable) {
                        bodyFailure = failure
                        throw failure
                    } finally {
                        try {
                            if (!db.autoCommit) {
                                db.rollback()
                                db.autoCommit = true
                            }
                        } finally {
                            val unlocked = unlockSessionLock(db)
                            if (!unlocked) {
                                val message = if (bodyFailure is SafeMigrationFailure) "${bodyFailure.message}; $UnlockFailed" else UnlockFailed
                                throw SafeMigrationFailure(message)
                            }
                        }
                    }
                }
            }
        } catch (failure: SafeMigrationFailure) {
            record(receipt(ReceiptStatus.Failed, failure.message))
            throw IllegalStateException(failure.message)
        } catch (_: Exception) {
            record(receipt(ReceiptStatus.Failed))
            error("Database migration failed; database details withheld")
        }
        return receipt(ReceiptStatus.Succeeded).also(record)
    }

    private fun ensureLedgerTable(db: Connection) {
        db.createStatement().use {
            it.execute("""
                CREATE TABLE IF NOT EXISTS public.schema_migrations (
                    version text PRIMARY KEY, name text NOT NULL, checksum text NOT NULL,
                    applied_at timestamptz NOT NULL DEFAULT now());
                ALTER TABLE public.schema_migrations ENABLE ROW LEVEL SECURITY;
                REVOKE ALL ON public.schema_migrations FROM anon, authenticated;
            """.trimIndent())
        }
    }

    private fun backendPid(db: Connection): Int = db.createStatement().use { statement ->
        statement.executeQuery("SELECT pg_backend_pid()").use { rows ->
            require(rows.next())
            val pid = rows.getInt(1)
            require(!rows.wasNull() && pid > 0)
            pid
        }
    }

    private fun unlockSessionLock(db: Connection): Boolean = db.createStatement().use { statement ->
        statement.executeQuery("SELECT pg_advisory_unlock($LockKey)").use { rows ->
            rows.next() && rows.getBoolean(1)
        }
    }

    private fun ledgerHead(applied: List<AppliedMigration>): String? =
        applied.maxByOrNull { it.version }?.let { "${it.version}:${it.checksum}" }

    private fun recordApplied(db: Connection, file: MigrationFile) {
        db.prepareStatement("INSERT INTO public.schema_migrations (version, name, checksum) VALUES (?, ?, ?)").use {
            it.setString(1, file.version)
            it.setString(2, file.name)
            it.setString(3, file.checksum)
            require(it.executeUpdate() == 1)
        }
    }

    internal fun runsWithoutTransaction(sql: String): Boolean = sql.lineSequence()
        .map(String::trim)
        .takeWhile { it.isEmpty() || it.startsWith("--") }
        .any { it == "-- dependeasy:no-transaction" }

    internal fun postgresStatements(sql: String, standardStrings: () -> Boolean = { true }): Sequence<String> = sequence {
        var start = 0
        var cursor = 0
        var parentheses = 0
        var hasSql = false
        var backslashEscapes: Boolean? = null
        var atomicBody = false
        var atBodyBoundary = false
        var previousWord = ""
        val openingWords = mutableListOf<String>()
        while (cursor < sql.length) {
            val char = sql[cursor]
            when {
                char.isPgWhitespace() -> cursor++
                sql.startsWith("--", cursor) -> cursor = lineCommentEnd(sql, cursor)
                sql.startsWith("/*", cursor) -> cursor = blockCommentEnd(sql, cursor)
                char == ';' && parentheses == 0 -> {
                    if (atomicBody) {
                        atBodyBoundary = true
                    } else {
                        if (hasSql) yield(sql.substring(start, cursor).trim { it.isPgWhitespace() })
                        start = cursor + 1
                        hasSql = false
                        backslashEscapes = null
                        openingWords.clear()
                    }
                    previousWord = ""
                    cursor++
                }
                else -> {
                    hasSql = true
                    val word = when {
                        char.equals('e', ignoreCase = true) && sql.getOrNull(cursor + 1) == '\'' -> {
                            cursor = quotedEnd(sql, cursor + 1, backslashEscapes = true)
                            ""
                        }
                        char == '\'' || char == '"' -> {
                            if (char == '\'' && backslashEscapes == null) backslashEscapes = !standardStrings()
                            cursor = quotedEnd(sql, cursor, char == '\'' && backslashEscapes == true)
                            ""
                        }
                        char.isPgIdentifierStart() -> {
                            val begin = cursor++
                            while (sql.getOrNull(cursor)?.let { it.isPgIdentifierPart() || it == '$' } == true) cursor++
                            sql.substring(begin, cursor).uppercase()
                        }
                        char == '$' -> {
                            cursor = dollarQuoteEnd(sql, cursor)
                            ""
                        }
                        else -> {
                            if (char == '(') parentheses++
                            if (char == ')') parentheses--
                            require(parentheses >= 0)
                            cursor++
                            ""
                        }
                    }
                    if (word.isNotEmpty() && openingWords.size < 4) openingWords.add(word)
                    when {
                        atomicBody && atBodyBoundary && word == "END" -> {
                            atomicBody = false
                            atBodyBoundary = false
                        }
                        !atomicBody && parentheses == 0 && previousWord == "BEGIN" && word == "ATOMIC" &&
                            startsRoutine(openingWords) -> {
                            atomicBody = true
                            atBodyBoundary = true
                        }
                        else -> atBodyBoundary = false
                    }
                    previousWord = word
                }
            }
        }
        require(parentheses == 0 && !atomicBody)
        if (hasSql) yield(sql.substring(start).trim { it.isPgWhitespace() })
    }

    private fun startsRoutine(words: List<String>): Boolean {
        if (words.firstOrNull() != "CREATE") return false
        val kind = if (words.getOrNull(1) == "OR" && words.getOrNull(2) == "REPLACE") words.getOrNull(3) else words.getOrNull(1)
        return kind == "FUNCTION" || kind == "PROCEDURE"
    }

    private fun Char.isPgWhitespace(): Boolean = this == ' ' || this == '\t' || this == '\n' || this == '\r' || this == '\u000c'

    private fun lineCommentEnd(sql: String, start: Int): Int {
        var cursor = start + 2
        while (cursor < sql.length && sql[cursor] != '\n' && sql[cursor] != '\r') cursor++
        return cursor
    }

    private fun blockCommentEnd(sql: String, start: Int): Int {
        var level = 1
        var cursor = start + 2
        while (cursor < sql.length && level > 0) {
            when {
                sql.startsWith("/*", cursor) -> {
                    level++
                    cursor += 2
                }
                sql.startsWith("*/", cursor) -> {
                    level--
                    cursor += 2
                }
                else -> cursor++
            }
        }
        require(level == 0)
        return cursor
    }

    private fun quotedEnd(sql: String, start: Int, backslashEscapes: Boolean): Int {
        val quote = sql[start]
        var cursor = start + 1
        while (cursor < sql.length) {
            val char = sql[cursor++]
            if (char == quote) {
                if (sql.getOrNull(cursor) == quote) {
                    cursor++
                } else {
                    val continuation = if (backslashEscapes) continuedStringStart(sql, cursor) else null
                    if (continuation == null) return cursor
                    cursor = continuation + 1
                }
            } else if (char == '\\' && backslashEscapes) {
                cursor++
            }
        }
        error("Unterminated SQL quote")
    }

    private fun continuedStringStart(sql: String, start: Int): Int? {
        var newline = false
        var cursor = start
        while (cursor < sql.length) {
            val char = sql[cursor]
            when {
                char.isPgWhitespace() -> {
                    if (char == '\n' || char == '\r') newline = true
                    cursor++
                }
                sql.startsWith("--", cursor) -> cursor = lineCommentEnd(sql, cursor)
                else -> return cursor.takeIf { newline && char == '\'' }
            }
        }
        return null
    }

    private fun Char.isPgIdentifierStart(): Boolean = this == '_' || this in 'a'..'z' || this in 'A'..'Z' || code >= 128

    private fun Char.isPgIdentifierPart(): Boolean = isPgIdentifierStart() || this in '0'..'9'

    private fun dollarQuoteEnd(sql: String, start: Int): Int {
        var end = start + 1
        if (sql.getOrNull(end)?.isPgIdentifierStart() == true) {
            end++
            while (sql.getOrNull(end)?.isPgIdentifierPart() == true) end++
        }
        if (sql.getOrNull(end) != '$') return start + 1
        val delimiter = sql.substring(start, end + 1)
        val closing = sql.indexOf(delimiter, end + 1)
        require(closing >= 0)
        return closing + delimiter.length
    }

    fun observe(plan: MigrationPlan, run: String, record: (DeployReceipt) -> Unit) {
        val now = System.currentTimeMillis()
        val service = when (val database = plan.spec.database) {
            is DatabaseMigrations.Postgres -> ServiceRef(plan.spec.node.name)
            is DatabaseMigrations.D1 -> database.deployment.service
            is DatabaseMigrations.ClickHouse -> database.service
        }
        record(DeployReceipt(plan.spec.node, plan.spec.environment, service, run, "migrations-plan",
            plan.gitSha, plan.runner, BuildModelReader.digest(BuildModelReader.json.encodeToString(plan)),
            BuildModelReader.digest(BuildModelReader.json.encodeToString(plan.files)),
            head(plan), null, ReceiptStatus.Succeeded, if (plan.spec.database is DatabaseMigrations.ClickHouse) "schema-observed" else "ledger-observed", now, now))
    }

    internal fun head(plan: MigrationPlan): String? = if (plan.spec.database is DatabaseMigrations.ClickHouse) plan.configurationDigest else plan.applied.lastOrNull()?.let {
        if (plan.spec.database is DatabaseMigrations.D1) it.name else "${it.version}:${it.checksum}"
    }

    fun planFile(root: File, node: NodeId, environment: Environment) = root.resolve(
        "${GradleProtocol.PlanDirectory}/migrations/${BuildModelReader.digest("$node:${environment.name}")}.json")

    fun retained(root: File, node: NodeId, environment: Environment): MigrationPlan =
        BuildModelReader.json.decodeFromString(planFile(root, node, environment).readText())

    fun store(root: File, plan: MigrationPlan) {
        val file = planFile(root, plan.spec.node, plan.spec.environment)
        file.parentFile.mkdirs()
        val temporary = File.createTempFile(".migrations-plan-", ".json", file.parentFile)
        try {
            temporary.writeText(BuildModelReader.json.encodeToString(plan))
            java.nio.file.Files.move(temporary.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally { temporary.delete() }
    }

    internal fun files(spec: MigrationSpec, root: File): List<MigrationFile> {
        val database = spec.database
        if (database is DatabaseMigrations.ClickHouse) {
            val ownership = ExternalFolders(root)
            val directory = WorkspaceInfrastructure.clickHouseMigrations(root, database.directory)
            return database.files.map { name ->
                val file = directory.resolve(name).canonicalFile
                require(file.parentFile == directory && file.isFile)
                MigrationFile(ownership.identitySource(file, "ClickHouse SQL"), name.removeSuffix(".sql"), name, BuildModelReader.digest(file))
            }
        }
        val ownership = ExternalFolders(root)
        val directory = if (database is DatabaseMigrations.D1) D1MigrationKernel.directory(database, root)
            else ownership.resolve(database.directory, "Migration directory")
        require(directory.isDirectory)
        return directory.listFiles().orEmpty().filter { it.name.matches(Regex("[0-9]{4}_[a-z0-9_]+\\.sql")) }.sortedBy { it.name }.map {
            require(it.canonicalFile.toPath().startsWith(directory.toPath()) && it.isFile)
            val path = if (database is DatabaseMigrations.D1) ownership.output("${database.directory}/${it.name}")
                else it.relativeTo(root.canonicalFile).invariantSeparatorsPath
            MigrationFile(path, it.name.take(4), it.name.substring(5).removeSuffix(".sql"), BuildModelReader.digest(it))
        }.also { files -> require(files.map { it.version }.distinct().size == files.size) }
    }

    private fun ledger(db: Connection): List<AppliedMigration> {
        val present = db.createStatement().use { statement -> statement.executeQuery("SELECT to_regclass('public.schema_migrations') IS NOT NULL").use { it.next(); it.getBoolean(1) } }
        if (!present) return emptyList()
        return db.createStatement().use { statement -> statement.executeQuery("SELECT version, name, checksum FROM public.schema_migrations ORDER BY version").use { rows ->
            buildList { while (rows.next()) add(AppliedMigration(rows.getString(1), rows.getString(2), rows.getString(3))) }
        } }
    }

    private fun requireNoDrift(files: List<MigrationFile>, applied: List<AppliedMigration>) {
        require(files.all { file -> applied.singleOrNull { it.version == file.version }?.let { it.checksum == file.checksum && it.name == file.name } != false })
    }
}
