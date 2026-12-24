package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.cloud.database.TypedWrite
import kotlinx.serialization.Serializable

/** Where a write lands, judged by the resolved connection rather than by the label a caller typed. */
@Serializable
enum class WriteEnvironment { Local, NonProduction, Production }

/** Who answers for a write: the principal it is attributed to, its kind, and the caller proof that asked for it. */
@Serializable
data class WriteIdentity(val principal: String, val kind: PrincipalKind, val caller: String) {
    init {
        require(principal.isNotBlank()) { "A write names the principal it is attributed to" }
        require(caller.isNotBlank()) { "A write names the caller that asked for it" }
    }
}

/** The decision that let a write through: the policy, the effect it classified and the plan digest it approved. */
@Serializable
data class WritePolicy(val name: String, val effect: String, val presenceVerified: Boolean, val plan: String) {
    init {
        require(name.isNotBlank() && effect.isNotBlank()) { "A write policy names itself and its effect" }
        require(plan.isNotBlank()) { "A write policy binds the plan digest it approved" }
    }
}

/**
 * One write target: the caller's id for it and a digest of the connection that id resolved to. A target that also
 * serves production, such as a staging alias of the production database, can only be admitted as a production write.
 */
@Serializable
data class WriteTarget(val id: String, val connectionDigest: String, val sharesProduction: Boolean = false) {
    init {
        require(id.isNotBlank()) { "A write target needs an id" }
        require(hexDigest.matches(connectionDigest)) { "A write target binds the SHA-256 of its connection" }
    }

    companion object {
        private val hexDigest = Regex("[0-9a-f]{64}")

        /** The digest an executor recomputes from the connection it is about to open. */
        fun connectionDigest(canonicalConnection: String): String =
            PlanSha256.digestHex(canonicalConnection.encodeToByteArray())
    }
}

/** The answer an executor gets when it checks an admission against the write it is about to dispatch. */
sealed interface AdmissionVerification {
    data object Valid : AdmissionVerification

    data class Refused(val code: String, val detail: String) : AdmissionVerification
}

/**
 * One admitted write: engine, target, identity, policy, environment, statement digest and classification, the
 * digest of its bound parameters, recovery point, receipt and expiry, sealed under one SHA-256 binding. An executor
 * re-verifies it immediately before dispatch and refuses anything that drifted, so the write that runs is exactly the
 * write that was admitted, with exactly the values that were admitted, it is recorded under the receipt it names, and
 * its recovery path is known before it starts.
 */
@Serializable
data class WriteAdmission(
    val version: Int = VERSION,
    val engine: StoreEngine,
    val target: WriteTarget,
    val identity: WriteIdentity,
    val policy: WritePolicy,
    val environment: WriteEnvironment,
    val environmentName: String,
    val statementDigest: String,
    val parameterDigest: String? = null,
    val statementClass: StatementClass,
    val engineClassification: String,
    val recovery: RecoveryPoint,
    val receipt: String,
    val issuedAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val bindingDigest: String = "",
) {
    fun computeBindingDigest(): String = PlanSha256.digestHex(canonical().encodeToByteArray())

    /**
     * Checks this admission against the statement, engine and connection an executor is about to use. A script carries
     * no [parameterDigest]; an admitted typed write is verified with the overload that takes it.
     */
    fun verify(
        statement: String,
        engine: StoreEngine,
        connectionDigest: String,
        nowMillis: Long,
        parameterDigest: String? = null,
    ): AdmissionVerification =
        windowRefusal(nowMillis)
            ?: integrityRefusal()
            ?: bindingRefusal(statement, engine, connectionDigest, parameterDigest)
            ?: AdmissionVerification.Valid

    /** Checks this admission against the typed write an executor is about to bind and send. */
    fun verify(
        write: TypedWrite,
        engine: StoreEngine,
        connectionDigest: String,
        nowMillis: Long,
    ): AdmissionVerification = verify(write.text, engine, connectionDigest, nowMillis, write.parameterDigest)

    private fun windowRefusal(nowMillis: Long): AdmissionVerification.Refused? {
        val lifetime = expiresAtEpochMillis - issuedAtEpochMillis
        return when {
            version != VERSION -> refused("unsupported_version", "Expected write admission v$VERSION, got v$version")
            lifetime !in 1L..MAX_TTL_MILLIS -> refused("invalid_expiry_window", "An admission lives at most 15 minutes")
            nowMillis < issuedAtEpochMillis -> refused("not_yet_valid", "The write admission was issued in the future")
            nowMillis > expiresAtEpochMillis -> refused("admission_expired", "The write admission expired; admit again")
            else -> null
        }
    }

    private fun integrityRefusal(): AdmissionVerification.Refused? =
        if (bindingDigest == computeBindingDigest()) {
            null
        } else {
            refused("digest_drift", "The write admission no longer matches its SHA-256 binding")
        }

    private fun bindingRefusal(
        statement: String,
        engine: StoreEngine,
        connectionDigest: String,
        parameterDigest: String?,
    ): AdmissionVerification.Refused? =
        when {
            engine != this.engine -> refused("engine_drift", "Admitted for ${this.engine}, dispatched to $engine")
            digestOf(statement) != statementDigest -> refused("statement_drift", "The statement was changed")
            parameterDigest != this.parameterDigest -> refused("parameter_drift", "The bound parameters were changed")
            connectionDigest != target.connectionDigest -> refused("target_drift", "${target.id} resolved elsewhere")
            classificationDrifted(statement) -> refused("classification_drift", "The statement classifies differently")
            else -> null
        }

    private fun classificationDrifted(statement: String): Boolean {
        val classified = EngineSafetyRegistry.forEngine(engine).classify(statement)
        return classified.statementClass != statementClass || classified.engineClassification != engineClassification
    }

    private fun canonical(): String =
        listOf(
            "v" to version.toString(),
            "engine" to engine.name,
            "target" to target.id,
            "connection" to target.connectionDigest,
            "shares" to target.sharesProduction.toString(),
            "principal" to identity.principal,
            "kind" to identity.kind.name,
            "caller" to identity.caller,
            "policy" to policy.name,
            "effect" to policy.effect,
            "presence" to policy.presenceVerified.toString(),
            "plan" to policy.plan,
            "environment" to "${environment.name}/$environmentName",
            "statement" to statementDigest,
            "parameters" to (parameterDigest ?: UNBOUND),
            "class" to statementClass.name,
            "engineClass" to engineClassification,
            "recovery" to "${recovery.kind}/${recovery.reference}/${recovery.supportsTransactionalRollback}",
            "receipt" to receipt,
            "window" to "$issuedAtEpochMillis/$expiresAtEpochMillis",
        ).joinToString("\n") { (label, value) -> "$label=${value.length}:$value" }

    companion object {
        const val VERSION: Int = 2
        const val MAX_TTL_MILLIS: Long = 15L * 60L * 1000L
        const val DEFAULT_TTL_MILLIS: Long = 2L * 60L * 1000L
        private const val UNBOUND = "none"

        /** The SHA-256 an executor recomputes from the exact statement bytes it is about to send. */
        fun digestOf(statement: String): String = PlanSha256.digestHex(statement.encodeToByteArray())

        private fun refused(code: String, detail: String) = AdmissionVerification.Refused(code, detail)
    }
}

/**
 * Everything an admitter knows about one write before deciding whether the combination is supported. A [typed] write
 * names its own [TypedWrite.text] as [statement], and its parameters are bound into the admission with it.
 */
data class WriteAdmissionRequest(
    val engine: StoreEngine,
    val target: WriteTarget,
    val identity: WriteIdentity,
    val policy: WritePolicy,
    val environment: WriteEnvironment,
    val environmentName: String,
    val statement: String,
    val receipt: String,
    val recovery: RecoveryPoint? = null,
    val ttlMillis: Long = WriteAdmission.DEFAULT_TTL_MILLIS,
    val typed: TypedWrite? = null,
)

sealed interface WriteAdmissionDecision {
    data class Admitted(val admission: WriteAdmission) : WriteAdmissionDecision

    data class Refused(val code: String, val detail: String) : WriteAdmissionDecision
}

/**
 * The shared write admission. Combinations the platform cannot execute or recover correctly are refused here, before
 * any credential is read or connection opened: engines without a write adapter, agents writing to a view-only store,
 * session-scoped PostgreSQL settings that would outlive their transaction on a pooled backend, recovery claims the
 * engine cannot honour, a production connection admitted under another environment, production writes without a
 * verified human presence proof, typed writes to an engine whose executor cannot bind parameters, and typed statements
 * that are not bounded data changes.
 */
object WriteAdmissions {
    val writableEngines: Set<StoreEngine> =
        setOf(StoreEngine.Postgres, StoreEngine.Memgraph, StoreEngine.D1, StoreEngine.ClickHouse)

    /** Engines whose executor prepares typed statements and binds their parameters. */
    val typedEngines: Set<StoreEngine> = setOf(StoreEngine.Postgres)

    const val MAX_STATEMENT_BYTES: Int = 262_144
    const val TRANSACTION_RECOVERY: String = "transaction"
    const val D1_BOOKMARK: String = "time_travel_bookmark"
    const val BACKUP_RECOVERY: String = "backup"
    private const val PREVIEW = 80

    private val boundedChanges = setOf(StatementClass.SingleRowDml, StatementClass.BoundedBatchDml)

    fun admit(request: WriteAdmissionRequest, nowMillis: Long): WriteAdmissionDecision {
        val recovery = request.recovery ?: recoveryFor(request.engine, nowMillis)
        refusal(request, recovery)?.let { return it }
        val classified = EngineSafetyRegistry.forEngine(request.engine).classify(request.statement)
        val draft =
            WriteAdmission(
                engine = request.engine,
                target = request.target,
                identity = request.identity,
                policy = request.policy,
                environment = request.environment,
                environmentName = request.environmentName,
                statementDigest = WriteAdmission.digestOf(request.statement),
                parameterDigest = request.typed?.parameterDigest,
                statementClass = classified.statementClass,
                engineClassification = classified.engineClassification,
                recovery = recovery,
                receipt = request.receipt,
                issuedAtEpochMillis = nowMillis,
                expiresAtEpochMillis = nowMillis + request.ttlMillis,
            )
        return WriteAdmissionDecision.Admitted(draft.copy(bindingDigest = draft.computeBindingDigest()))
    }

    /** The recovery path each engine actually offers, stated before the write runs. */
    fun recoveryFor(engine: StoreEngine, nowMillis: Long): RecoveryPoint =
        when (engine) {
            StoreEngine.Postgres, StoreEngine.Memgraph, StoreEngine.SQLite ->
                RecoveryPoint(
                    kind = TRANSACTION_RECOVERY,
                    reference = "single-transaction",
                    supportsTransactionalRollback = true,
                    notes = "A statement or commit the engine rejects rolls the whole transaction back; " +
                        "undoing a committed write needs the store's backup or point-in-time recovery",
                )

            StoreEngine.D1 ->
                RecoveryPoint(
                    kind = D1_BOOKMARK,
                    reference = "timestamp:${nowMillis / 1000}",
                    supportsTransactionalRollback = false,
                    notes = "D1 has no interactive transaction; Time Travel restores the database to before the write",
                )

            StoreEngine.ClickHouse ->
                RecoveryPoint(
                    kind = BACKUP_RECOVERY,
                    reference = "latest-backup",
                    supportsTransactionalRollback = false,
                    notes = "ClickHouse inserts and mutations are not transactional; recovery restores from backup",
                )
        }

    private fun refusal(request: WriteAdmissionRequest, recovery: RecoveryPoint): WriteAdmissionDecision.Refused? =
        shapeRefusal(request)
            ?: typedRefusal(request)
            ?: engineRefusal(request)
            ?: recoveryRefusal(request.engine, request.statement, recovery)
            ?: environmentRefusal(request)

    private fun typedRefusal(request: WriteAdmissionRequest): WriteAdmissionDecision.Refused? {
        val typed = request.typed ?: return null
        val contract = EngineSafetyRegistry.forEngine(request.engine)
        val unbounded = typed.statements.firstOrNull { contract.classify(it.sql).statementClass !in boundedChanges }
        return when {
            request.engine !in typedEngines ->
                refused("typed_write_unsupported", "${request.engine} has no executor that binds typed parameters")

            request.statement != typed.text -> refused("typed_text_drift", "A typed write is admitted as its own text")

            unbounded != null ->
                refused(
                    "typed_statement_class",
                    "A typed write inserts, or updates and deletes under WHERE: ${unbounded.sql.take(PREVIEW)}",
                )

            else -> null
        }
    }

    private fun shapeRefusal(request: WriteAdmissionRequest): WriteAdmissionDecision.Refused? {
        val bytes = request.statement.encodeToByteArray().size
        val lifetimes = 1L..WriteAdmission.MAX_TTL_MILLIS
        return when {
            request.engine !in writableEngines -> refused("no_write_adapter", "${request.engine} has no write adapter")
            request.statement.isBlank() -> refused("empty_statement", "Enter the statement to write")
            bytes > MAX_STATEMENT_BYTES -> refused("statement_too_large", "A write is at most 256 KiB")
            request.environmentName.isBlank() -> refused("unnamed_environment", "A write names its environment")
            request.receipt.isBlank() -> refused("missing_receipt", "A write records its outcome under a receipt")
            request.ttlMillis !in lifetimes -> refused("invalid_ttl", "Admit for 1 ms to 15 min")
            else -> null
        }
    }

    private fun engineRefusal(request: WriteAdmissionRequest): WriteAdmissionDecision.Refused? {
        if (request.engine == StoreEngine.ClickHouse && request.identity.kind == PrincipalKind.AGENT) {
            return refused("agent_view_only", "Agents read ClickHouse with readonly=1 and cannot write to it")
        }
        if (request.engine != StoreEngine.Postgres) return null
        val session = SessionSettingGuard.violation(request.statement) ?: return null
        return refused(
            "session_setting",
            "$session: on a transaction pooler such as port 6543 it would persist on a shared backend. " +
                "Use SET LOCAL or BEGIN READ ONLY, which end with the transaction",
        )
    }

    private fun recoveryRefusal(
        engine: StoreEngine,
        statement: String,
        recovery: RecoveryPoint,
    ): WriteAdmissionDecision.Refused? {
        val engineRollsBack = EngineSafetyRegistry.forEngine(engine).supportsTransactionalRollback
        val outside = engine == StoreEngine.Postgres && MigrationDryRun.hasOutsideTransaction(statement)
        val transactional = engineRollsBack && !outside
        return when {
            recovery.supportsTransactionalRollback != transactional ->
                refused(
                    "recovery_mismatch",
                    "$engine ${if (transactional) "rolls back" else "cannot roll back"} this write transactionally; " +
                        "the stated recovery point claims otherwise",
                )

            engine == StoreEngine.D1 && recovery.kind != D1_BOOKMARK ->
                refused("missing_d1_bookmark", "D1 writes recover through a Time Travel bookmark")

            else -> null
        }
    }

    private fun environmentRefusal(request: WriteAdmissionRequest): WriteAdmissionDecision.Refused? {
        val production = request.environment == WriteEnvironment.Production
        return when {
            request.target.sharesProduction && !production ->
                refused("shared_production", "${request.target.id} also serves production; admit a production write")

            production && !request.policy.presenceVerified ->
                refused("production_presence", "Production writes need a verified human presence proof for this plan")

            else -> null
        }
    }

    private fun refused(code: String, detail: String) = WriteAdmissionDecision.Refused(code, detail)
}
