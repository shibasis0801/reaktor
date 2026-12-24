package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.tooling.SafetyClass
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Where a call's effect lands. An in-process tool's destructive hint describes this host, not production. */
enum class TargetLocality { InProcess, Remote }

/**
 * Registered operations and bound effects determine the mandatory floor. A supplied production
 * target can raise the floor. A supplied staging name cannot lower a trusted production effect.
 */
object ProductionTargets {
    private val productionNames = setOf("production", "prod", "prd", "live")
    private val environmentKeys = setOf("env", "envname", "stage", "tostage", "targetenv", "track", "target")
    private val words = Regex("[A-Z]?[a-z0-9]+|[A-Z]+(?![a-z])")
    private val critical = setOf("auth", "iam", "billing", "payments", "identity")
    private val databases = setOf("db", "database", "postgres", "memgraph", "d1", "sqlite", "clickhouse")
    private val deployment = setOf("deploy", "promote", "publish", "rollout")
    private val storeOperations = setOf("release.deploy", "release.promote")

    fun action(
        effect: SafetyClass,
        arguments: JsonObject,
        locality: TargetLocality,
        operation: String = "",
    ): ProductionAction {
        if (!effect.requiresApproval) return ProductionAction.Ordinary
        val store = operation in storeOperations
        val bound = boundToProduction(arguments, store)
        if (store && bound) return ProductionAction.StoreRelease
        if (effect == SafetyClass.DataMigration) return ProductionAction.IrreversibleDatabaseMutation
        if (effect == SafetyClass.Destructive) return destructive(bound, locality)
        val declared = effect == SafetyClass.ProductionReversibleWrite || effect == SafetyClass.CredentialWrite
        val terms = words.findAll(operation).map { it.value.lowercase() }.toList()
        return when {
            (bound || declared) && terms.any { it in critical } -> ProductionAction.CriticalIdentityOrBilling
            (bound || declared) && terms.any { it in databases } -> ProductionAction.ProductionDatabaseWrite
            (bound || declared && !store) && terms.lastOrNull() in deployment ->
                ProductionAction.ProductionDeployment
            bound && (effect != SafetyClass.SourceWrite || locality == TargetLocality.Remote) ->
                ProductionAction.IrreversibleDatabaseMutation
            else -> ProductionAction.Ordinary
        }
    }

    /** A deep target cannot disappear behind a recursion cutoff. Only environment fields carry a binding. */
    fun boundToProduction(arguments: JsonObject): Boolean = boundToProduction(arguments, store = false)

    private fun boundToProduction(arguments: JsonObject, store: Boolean): Boolean {
        val pending = ArrayDeque<Pair<JsonElement, Boolean>>()
        pending.add(arguments to false)
        while (pending.isNotEmpty()) {
            val (value, environment) = pending.removeLast()
            when (value) {
                is JsonObject -> value.forEach { (key, child) ->
                    val stage = key.lowercase().filter(Char::isLetterOrDigit) in setOf("stage", "tostage")
                    val internal = store && stage && child == JsonPrimitive("ProdInternal")
                    if (!internal) pending.add(child to environmentKey(key))
                }
                is JsonArray -> value.forEach { pending.add(it to environment) }
                is JsonPrimitive -> if (environment && value.isString && namesProduction(value.content)) return true
            }
        }
        return false
    }

    /** First word of an environment value: `prod-eu` and `ProdAll` are production, `pre-prod` is not. */
    fun namesProduction(value: String): Boolean =
        words.find(value)?.value?.lowercase() in productionNames

    private fun destructive(bound: Boolean, locality: TargetLocality): ProductionAction =
        if (locality == TargetLocality.Remote || bound) {
            ProductionAction.IrreversibleDatabaseDelete
        } else {
            ProductionAction.Ordinary
        }

    private fun environmentKey(key: String): Boolean {
        val normalized = key.lowercase().filter(Char::isLetterOrDigit)
        return "environment" in normalized || normalized in environmentKeys
    }
}
