package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.graph.ContractRole
import dev.shibasis.reaktor.graph.consumes
import dev.shibasis.reaktor.graph.contracts
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.mcp.ToolDefinition
import dev.shibasis.reaktor.mcp.ToolNode
import dev.shibasis.reaktor.portgraph.graph.connect
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.CallAttributes
import dev.shibasis.reaktor.service.contract.CallFailure
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.telemetry.export.ClientOperations
import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.RunEventSink
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.WorkspaceId
import dev.shibasis.reaktor.tooling.kernel.KernelApi
import dev.shibasis.reaktor.tooling.mcp.door.CallLog
import dev.shibasis.reaktor.tooling.mcp.door.CallerProof
import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval
import dev.shibasis.reaktor.tooling.mcp.door.DoorApprovalStore
import dev.shibasis.reaktor.tooling.mcp.door.DoorPolicy
import dev.shibasis.reaktor.tooling.mcp.door.PresenceVerifier
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.mcp.door.TargetLocality
import dev.shibasis.reaktor.tooling.operation.OperationGate.Entry
import io.opentelemetry.kotlin.ExperimentalApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicLong

@Serializable
internal data class OperationCatalogRequest(
    @Describe("Words that must all appear in the id or summary") val query: String? = null,
    @Describe("Only operations in this domain, the part of the id before the first dot") val domain: String? = null,
    @Describe("Include shadowed compatibility aliases (agent.*, duplicate hangar.devtools-*) in the listing (defaults to false; pass true or --all to include aliases)") val includeAliases: Boolean = false,
    @Describe("Shorthand for includeAliases=true (--all): return every operation including shadowed compatibility aliases") val all: Boolean = false,
)

open class OperationNode(graph: Graph, val provider: String, private val declared: List<Operation<*, *>> = emptyList()) : BasicNode(graph) {
    open val operations: List<Operation<*, *>> get() = declared
    init { require(declared.distinctBy { it.id }.size == declared.size) { "Duplicate operation ids from $provider" } }
}

class OperationAuthority(
    val policy: DoorPolicy = DoorPolicy(),
    val approvals: DoorApprovalStore? = null,
    val log: CallLog? = null,
    val onApprovalNeeded: (DoorApproval) -> Unit = {},
    val model: OperationModel? = null,
    val runs: Pair<WorkspaceId, RunEventSink>? = null,
    val telemetry: ClientOperations? = null,
    val presenceVerifier: PresenceVerifier = PresenceVerifier { _, _ -> false },
)

data class ModelVerdict(val allowed: Boolean, val enforced: Boolean, val rule: String, val record: JsonObject)

fun interface OperationModel {
    fun decide(caller: CallCaller, provider: String, operation: OperationId): ModelVerdict?
}

@OptIn(ExperimentalApi::class)
class OperationKernel(
    private val graph: Graph,
    private val authority: OperationAuthority,
    private val json: Json = OperationJson,
    private val preferred: Map<OperationId, OperationId> = emptyMap(),
    skipAllowedRunReceiptFor: Set<OperationId> = emptySet(),
) {
    private val structureVersion = AtomicLong(1L)
    private val cacheLock = Any()
    @Volatile private var cachedDispatch: CompiledDispatch? = null

    init {
        graph.onStructure { structureVersion.incrementAndGet() }
    }

    val gate = OperationGate(authority, json, skipAllowedRunReceiptFor) { id ->
        val state = compiled()
        if (id in state.contractsById) state.legacyById[id] else state.entriesById[id]
    }

    private val own = listOf(
        operation<OperationCatalogRequest, List<CatalogEntry>>("operation.catalog", "Lists the operations this workspace offers, with their effect, the preferred ones first; " +
            "shadowed compatibility aliases (agent.*, duplicate hangar.devtools-*) are hidden by default — pass all=true or includeAliases=true to include them. Describe one before calling it with unfamiliar arguments.") { query ->
            catalog(includeAliases = query.includeAliases || query.all)
                .filter { query.domain == null || it.id.domain == query.domain }
                .filter { entry -> query.query.let { text -> text.isNullOrBlank() || text.lowercase().split(' ').all { word -> word in entry.id.value || word in entry.summary.lowercase() } } }
        },
        operation<DescribeRequest, OperationDescriptor>("operation.describe", "One operation's input and output schema and its effect.") { request ->
            describe(request.operation) ?: error("Unknown operation ${request.operation}")
        },
    ).map { it.entry("kernel", graph.coroutineScope) }

    @Suppress("UNCHECKED_CAST")
    fun connectContracts() {
        val connected = graph.nodes.filterIsInstance<ContractCall>().mapTo(hashSetOf()) { it.call.call.id }
        var attachedAny = false
        graph.contracts().filter { it.role == ContractRole.Server && it.coroutineScope.isActive && it.api.id != dev.shibasis.reaktor.tooling.kernel.KernelApi.Id }.forEach { node ->
            node.api.operations.filterIsInstance<Call<*, *>>().filterNot { it.id in connected }.forEach { operation ->
                val client = ContractCall(graph, operation as Call<Any?, Any?>)
                graph.attach(client)
                connect(client, node)
                attachedAny = true
            }
        }
        if (attachedAny) structureVersion.incrementAndGet()
    }

    fun catalog(includeAliases: Boolean = true): List<CatalogEntry> {
        val state = compiled()
        return if (includeAliases) state.catalogAll else state.catalogCanonical
    }

    suspend fun describe(id: OperationId): OperationDescriptor? = compiled().entriesById[id]?.describe?.invoke()

    fun access(seats: List<String>, includeAliases: Boolean = true): List<OperationAccess> {
        val state = compiled()
        val listed = if (includeAliases) state.catalogAll else state.catalogCanonical
        return listed.map { catalog ->
            val entry = state.entriesById.getValue(catalog.id)
            val access = seats.associateWith { seat -> catalogAccess(entry, seat) }
            OperationAccess(catalog.id, catalog.summary, catalog.effect, catalog.provider, access)
        }
    }

    private fun catalogAccess(entry: Entry, seatName: String): Access {
        val seat = authority.policy.seat(seatName)
        val invocation = Invocation(entry.catalog.id, caller = CallCaller(seatName))
        val declared = runCatching {
            entry.rules.productionAction(invocation.arguments, invocation.caller)
        }.getOrDefault(ProductionAction.Ordinary)
        val unreviewed = Review(person = false, phrase = null)
        val bound = BoundCall(
            invocation, entry.catalog.effect, declared, unreviewed, entry.rules.locality, entry.rules.hasDeclaredEffect,
        )
        val action = ProductionPresence.enforce(bound).action
        val access = seat.operationPolicy().assess(entry.catalog.effect, action)
        val canPrepare = access == Access.Ask && action == ProductionAction.Ordinary && bound.canPrepareLocally(seat)
        val review = runCatching {
            entry.rules.review(invocation.arguments, invocation.caller)
        }.getOrDefault(Review(person = true, phrase = null))
        val reviewed = when {
            access == Access.Allowed || canPrepare -> if (review.needsApproval(seat)) Access.Ask else Access.Allowed
            else -> access
        }
        return if (reviewed == Access.Ask && authority.approvals == null) Access.Refused else reviewed
    }

    suspend fun invoke(invocation: Invocation): Outcome = invokeWithProof(invocation, CallerProof.UnsignedAgent)

    /** Used by an authenticated host adapter. The gate verifies presence against the exact call. */
    suspend fun invokeWithProof(invocation: Invocation, proof: CallerProof): Outcome {
        val state = compiled()
        val operation = state.contractsById[invocation.operation] ?: return gate.invoke(invocation, proof = proof)
        return runCatchingCancellable<Outcome> {
            Outcome.Completed(callContract(operation, invocation, proof, state))
        }.getOrElse { failure ->
            when (failure) {
                is Rejected -> failure.problemAs<Outcome>() ?: Outcome.Failed(failure.message ?: "Rejected")
                is InvalidArguments -> invalidArguments(invocation.operation, failure.message)
                is CallFailure -> Outcome.Failed(failure.message ?: "Contract call failed")
                is Exception -> Outcome.Failed(failure.message ?: failure::class.simpleName.orEmpty())
                else -> throw failure
            }
        }
    }

    private fun compiled(): CompiledDispatch {
        val version = structureVersion.get()
        val current = cachedDispatch
        if (current != null && current.isValid(version)) return current
        return synchronized(cacheLock) {
            val latestVersion = structureVersion.get()
            val again = cachedDispatch
            if (again != null && again.isValid(latestVersion)) return@synchronized again
            buildCompiled(latestVersion).also { cachedDispatch = it }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun buildCompiled(version: Long): CompiledDispatch {
        val nodes = graph.nodes
        val watchedActiveNodes = ArrayList<Node>()
        val dynamicOperationSnapshots = ArrayList<Pair<OperationNode, List<Operation<*, *>>>>()
        val watchedToolNodes = ArrayList<Pair<ToolNode, List<ToolDefinition>>>()

        val contractMap = LinkedHashMap<OperationId, Call<Any?, Any?>>()
        val contractClients = HashMap<String, ContractCall?>()
        for (node in graph.contracts()) {
            if (node.role == ContractRole.Server && node.coroutineScope.isActive && node.api.id != KernelApi.Id) {
                watchedActiveNodes.add(node)
                val prefix = node.api.id.substringAfterLast('.')
                for (operation in node.api.operations) {
                    if (operation is Call<*, *>) {
                        contractMap[OperationId("$prefix.${operation.name}")] = operation as Call<Any?, Any?>
                    }
                }
            }
        }

        val typedEntries = ArrayList<Entry>()
        val toolNodes = ArrayList<ToolNode>()
        for (node in nodes) {
            when (node) {
                is ContractCall -> {
                    val opId = node.call.call.id
                    contractClients[opId] = if (opId in contractClients) null else node
                }
                is OperationNode -> if (node.coroutineScope.isActive) {
                    watchedActiveNodes.add(node)
                    val ops = node.operations.toList()
                    if (node.javaClass != OperationNode::class.java) {
                        dynamicOperationSnapshots.add(node to ops)
                    }
                    for (op in ops) {
                        typedEntries.add(op.entry(node.provider, node.coroutineScope))
                    }
                }
                is ToolNode -> if (!node.isClosed) {
                    toolNodes.add(node)
                }
                else -> Unit
            }
        }

        val taken = HashSet<OperationId>(own.size + typedEntries.size)
        for (entry in own) taken.add(entry.catalog.id)
        for (entry in typedEntries) taken.add(entry.catalog.id)

        val legacyToolEntries = ArrayList<Entry>()
        for (node in toolNodes) {
            val defs = node.definitions.toList()
            watchedToolNodes.add(node to defs)
            for (definition in defs) {
                val id = legacyId(definition.name)?.takeIf(taken::add) ?: continue
                val provider = node.label.ifBlank { node::class.simpleName ?: "graph" }
                val descriptor = OperationDescriptor(id, definition.description, definition.effect(), provider, definition.inputSchema, definition.outputSchema)
                val rules = CallRules(
                    effect = { _, _ -> descriptor.effect }, locality = definition.locality(), hasDeclaredEffect = definition.effect != null,
                )
                legacyToolEntries.add(
                    Entry(
                        CatalogEntry(id, definition.description, descriptor.effect, provider), { descriptor }, rules,
                    ) { _, arguments ->
                        val result = node.execute(definition.name, arguments)
                        if (result.isError) error(result.data.errorText()) else result.data
                    },
                )
            }
        }

        val legacyList = ArrayList<Entry>(own.size + typedEntries.size + legacyToolEntries.size)
        legacyList.addAll(own)
        for (entry in typedEntries) {
            if (entry.catalog.id !in OwnIds) legacyList.add(entry)
        }
        legacyList.addAll(legacyToolEntries)

        val legacyById = LinkedHashMap<OperationId, Entry>(legacyList.size)
        for (entry in legacyList) {
            legacyById[entry.catalog.id] = entry
        }

        val projectedContracts = LinkedHashMap<OperationId, Entry>(contractMap.size)
        for ((id, operation) in contractMap) {
            projectedContracts[id] = gate.projectedEntry(id, operation, legacyById[id]) { call, _ ->
                callContract(operation, call.invocation, CallerProof.UnsignedAgent)
            }
        }

        val combined = LinkedHashMap<OperationId, Entry>(projectedContracts.size + legacyById.size)
        combined.putAll(projectedContracts)
        for ((id, entry) in legacyById) {
            if (id !in combined) combined[id] = entry
        }

        val combinedIds = combined.keys
        val entriesById = LinkedHashMap<OperationId, Entry>(combined.size)
        val entriesList = ArrayList<Entry>(combined.size)
        for (entry in combined.values) {
            val canonicalId = shadowCanonicalId(entry.catalog.id, combinedIds)
            val canonical = canonicalId?.takeIf { it != entry.catalog.id }?.let { combined[it] }
            val resolved = if (canonical != null && entry.catalog.id !in projectedContracts) {
                val syncedEffect = canonical.catalog.effect
                Entry(
                    catalog = entry.catalog.copy(effect = syncedEffect),
                    describe = { entry.describe().copy(effect = syncedEffect) },
                    rules = entry.rules.copy(
                        effect = { args, caller ->
                            runCatching { canonical.rules.effect(args, caller) }.getOrDefault(syncedEffect)
                        },
                        locality = canonical.rules.locality,
                        hasDeclaredEffect = canonical.rules.hasDeclaredEffect,
                    ),
                    execute = entry.execute,
                )
            } else {
                entry
            }
            entriesById[resolved.catalog.id] = resolved
            entriesList.add(resolved)
        }

        val present = entriesById.keys
        val allCatalog = ArrayList<CatalogEntry>(entriesList.size)
        val canonicalCatalog = ArrayList<CatalogEntry>(entriesList.size)
        for (entry in entriesList) {
            val catalog = entry.catalog
            val shadowTarget = shadowCanonicalId(catalog.id, present)
            val target = preferred[catalog.id]?.takeIf { it in present } ?: shadowTarget
            val withPrefer = catalog.copy(prefer = target)
            allCatalog.add(withPrefer)
            if (shadowTarget == null) canonicalCatalog.add(withPrefer)
        }
        val catalogOrder = compareBy<CatalogEntry>({ it.prefer != null }, { it.id.value })
        allCatalog.sortWith(catalogOrder)
        canonicalCatalog.sortWith(catalogOrder)

        return CompiledDispatch(
            structureVersion = version,
            contractsById = contractMap,
            contractClientsById = contractClients,
            legacyById = legacyById,
            entriesById = entriesById,
            entriesList = entriesList,
            catalogAll = allCatalog,
            catalogCanonical = canonicalCatalog,
            watchedActiveNodes = watchedActiveNodes,
            dynamicOperationSnapshots = dynamicOperationSnapshots,
            watchedToolNodes = watchedToolNodes,
        )
    }

    private suspend fun callContract(
        operation: Call<Any?, Any?>,
        invocation: Invocation,
        proof: CallerProof,
        state: CompiledDispatch = compiled(),
    ): JsonElement {
        val request = try {
            json.decodeFromJsonElement(operation.request, invocation.arguments)
        } catch (failure: IllegalArgumentException) {
            throw InvalidArguments(failure)
        }
        val attributes = buildMap<String, Any?> {
            put(OperationGate.CallerAttribute, invocation.caller)
            put(OperationGate.PROOF_ATTRIBUTE, proof)
            invocation.requestId?.let { put(OperationGate.RequestIdAttribute, it) }
        }
        return withContext(CallAttributes(attributes)) {
            val client = state.contractClientsById[operation.id]
                ?: error("The operation adapter for ${operation.id} has not been wired")
            json.encodeToJsonElement(operation.response, client.call(request))
        }
    }

    private class CompiledDispatch(
        val structureVersion: Long,
        val contractsById: Map<OperationId, Call<Any?, Any?>>,
        val contractClientsById: Map<String, ContractCall?>,
        val legacyById: Map<OperationId, Entry>,
        val entriesById: Map<OperationId, Entry>,
        val entriesList: List<Entry>,
        val catalogAll: List<CatalogEntry>,
        val catalogCanonical: List<CatalogEntry>,
        val watchedActiveNodes: List<Node>,
        val dynamicOperationSnapshots: List<Pair<OperationNode, List<Operation<*, *>>>>,
        val watchedToolNodes: List<Pair<ToolNode, List<ToolDefinition>>>,
    ) {
        fun isValid(currentVersion: Long): Boolean {
            if (structureVersion != currentVersion) return false
            for (node in watchedActiveNodes) {
                if (!node.coroutineScope.isActive) return false
            }
            for ((node, previousOps) in dynamicOperationSnapshots) {
                if (node.operations != previousOps) return false
            }
            for ((node, previousDefs) in watchedToolNodes) {
                if (node.isClosed || node.definitions != previousDefs) return false
            }
            return true
        }
    }

    private fun Operation<*, *>.entry(provider: String, scope: CoroutineScope): Entry {
        val rules = CallRules(
            ::classifiedEffect, appliesOwnPlan, { args, _ -> confirmationPhraseFor?.invoke(args) },
            { args, _ -> personFor(args) }, productionActionFor,
            bindsAuthPlan = id.value == "auth.apply" && effect == SafetyClass.DataMigration,
        )
        val catalog = CatalogEntry(id, summary, effect, provider, subject)
        return Entry(catalog, { describeResolved(provider) }, rules) { call, args ->
            currentCoroutineContext().ensureActive()
            val invocation = scope.async(currentCoroutineContext().minusKey(Job)) { execute(call, args, json) }
            try { invocation.await() } finally { invocation.cancel() }
        }
    }

    private class ContractCall(graph: Graph, operation: Call<Any?, Any?>) : BasicNode(graph) {
        override val label = "Operation adapter ${operation.id}"
        val call by consumes(operation)
    }

    private companion object {
        val OwnIds = setOf(OperationId("operation.catalog"), OperationId("operation.describe"))

        fun legacyId(name: String): OperationId? {
            val dotted = name.lowercase().replace('_', '.').let { if ('.' in it) it else "tool.$it" }
            return dotted.takeIf(OperationId.Pattern::matches)?.let(::OperationId)
        }

        fun shadowCanonicalId(id: OperationId, present: Set<OperationId>): OperationId? {
            if (id.value.startsWith("agent.")) {
                val candidate = id.value.removePrefix("agent.")
                    .takeIf(OperationId.Pattern::matches)
                    ?.let(::OperationId)
                if (candidate != null && candidate in present) return candidate
            }
            if (id.value.startsWith("hangar.devtools-")) {
                val rest = id.value.removePrefix("hangar.devtools-")
                val candidates = buildList {
                    add("devtools.${rest.replace('-', '.')}")
                    var current = rest
                    while ('-' in current) {
                        current = current.replaceFirst('-', '.')
                        add("devtools.$current")
                    }
                    add("devtools.$rest")
                }.distinct()
                for (raw in candidates) {
                    val candidate = raw.takeIf(OperationId.Pattern::matches)?.let(::OperationId)
                    if (candidate != null && candidate in present) return candidate
                }
            }
            return null
        }

        /** An in-process tool's destructive hint is about this host unless it says it reaches the open world. */
        fun ToolDefinition.locality() = if (openWorld) TargetLocality.Remote else TargetLocality.InProcess

        fun ToolDefinition.effect(): SafetyClass {
            effect?.let { declared ->
                SafetyClass.entries.firstOrNull { it.name.equals(declared, ignoreCase = true) }?.let { return it }
            }
            return when {
                readOnly -> SafetyClass.ReadOnly
                destructive -> SafetyClass.Destructive
                openWorld -> SafetyClass.UnknownRemoteEffect
                else -> SafetyClass.LocalArtifactWrite
            }
        }

        fun JsonElement.errorText(): String =
            (this as? JsonObject)?.get("error")?.jsonPrimitive?.content ?: toString()
    }
}
