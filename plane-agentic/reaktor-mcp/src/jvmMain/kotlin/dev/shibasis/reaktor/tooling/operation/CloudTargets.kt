package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.cloud.api.ApiOperation
import dev.shibasis.reaktor.cloud.api.CloudApis
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.mcp.door.ProductionTargets
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The red-list action of a generic cloud call, from the API surface and operation it resolves to. Every vendor
 * endpoint is production: no workspace declaration binds a cloud API target to a non-production environment,
 * so deletes always need hardware presence and so do writes to data stores, SQL or a production environment.
 */
internal object CloudTargets {
    const val WRITE = "cloud.api.write"
    const val DELETE = "cloud.api.delete"

    private val critical = setOf("billing", "payments", "auth", "iam", "identity")
    private val words = Regex("[A-Z]?[a-z0-9]+|[A-Z]+(?![a-z])")
    private val destroying = setOf("drop", "truncate", "wipe", "prune", "erase", "destroy")
    private val dataStores = setOf(
        "sql", "sqladmin", "query", "queries", "database", "databases", "db", "d1", "migration", "migrations",
        "migrate", "schema", "schemas", "table", "tables", "rows", "postgres", "postgresql", "mysql", "pg",
        "hyperdrive", "kv", "firestore", "datastore", "spanner", "bigquery", "bigtable", "bigtableadmin", "alloydb",
        "memgraph", "sqlite", "clickhouse", "redis", "memcache", "documents", "restore", "backup", "backups",
        "pitr", "dml", "ddl",
    )
    private val statementKeys = setOf("sql", "query", "queries", "statement", "statements")

    /** Classifies the call before admission, from the operation key exactly as [CloudApis] resolves it. */
    fun action(name: String, arguments: JsonObject): ProductionAction = when (name) {
        DELETE -> ProductionAction.IrreversibleDatabaseDelete
        WRITE -> write(target(arguments), arguments.callArguments())
        else -> ProductionAction.Ordinary
    }

    /** The same rule over the resolved method, path and tags, checked again just before the request is sent. */
    fun resolved(name: String, operation: ApiOperation, arguments: JsonObject): ProductionAction {
        if (name == DELETE || operation.method.equals("DELETE", ignoreCase = true)) {
            return ProductionAction.IrreversibleDatabaseDelete
        }
        if (name != WRITE) return ProductionAction.Ordinary
        val target = listOf(operation.key, operation.path) + operation.tags
        return write(target.flatMap(::terms).toSet(), arguments.callArguments())
    }

    private fun target(arguments: JsonObject): Set<String> {
        val key = (arguments["operation"] as? JsonPrimitive)?.contentOrNull ?: return emptySet()
        return (terms(key) + terms(CloudApis.surfaceOf(key)) + terms(key.substringAfterLast(':'))).toSet()
    }

    private fun write(target: Set<String>, arguments: JsonObject): ProductionAction = when {
        target.any(destroying::contains) -> ProductionAction.IrreversibleDatabaseDelete
        target.any(critical::contains) -> ProductionAction.CriticalIdentityOrBilling
        target.any { it == "deploy" || it == "deployments" } -> ProductionAction.ProductionDeployment
        target.any(dataStores::contains) -> ProductionAction.IrreversibleDatabaseMutation
        carriesStatement(arguments) -> ProductionAction.IrreversibleDatabaseMutation
        ProductionTargets.boundToProduction(arguments) -> ProductionAction.IrreversibleDatabaseMutation
        else -> ProductionAction.Ordinary
    }

    private fun carriesStatement(arguments: JsonObject): Boolean {
        val pending = ArrayDeque<JsonElement>()
        pending.add(arguments)
        while (pending.isNotEmpty()) {
            when (val next = pending.removeLast()) {
                is JsonObject -> {
                    if (next.keys.any { it.lowercase() in statementKeys }) return true
                    pending.addAll(next.values)
                }
                is JsonArray -> pending.addAll(next)
                is JsonPrimitive -> Unit
            }
        }
        return false
    }

    private fun terms(text: String): List<String> = words.findAll(text).map { it.value.lowercase() }.toList()

    private fun JsonObject.callArguments(): JsonObject = this["arguments"] as? JsonObject ?: JsonObject(emptyMap())
}
