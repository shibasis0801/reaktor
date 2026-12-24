package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.mcp.McpMessageHandler
import dev.shibasis.reaktor.mcp.McpReadResource
import dev.shibasis.reaktor.mcp.McpTool
import dev.shibasis.reaktor.mcp.ReaktorMcpServer
import dev.shibasis.reaktor.mcp.objectSchema
import dev.shibasis.reaktor.mcp.stringSchema
import dev.shibasis.reaktor.mcp.suspendingMcpTool
import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.CallCatalog
import dev.shibasis.reaktor.tooling.CallRequest
import dev.shibasis.reaktor.tooling.ProviderAvailability
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.ToolingCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** A provider as the door presents it. */
class DoorMount(
    val provider: McpLinkProvider,
    val mode: DoorMode = DoorMode.OnDemand,
    /** In front of every call name; empty keeps the provider's own names, which is right for Reaktor's own servers. */
    val prefix: String = "",
    val title: String = provider.providerId,
    val offlineHint: String? = null,
    /** This provider also enforces its own operation policy. Direct calls still pass the door's floor. */
    val selfGoverned: Boolean = false,
    val callClasses: Map<String, SafetyClass> = emptyMap(),
    val trustReadOnlyHint: Boolean = false,
    val sqlArguments: Map<String, String> = emptyMap(),
) {
    /** Treat a recognized read as [SafetyClass.LiveRead] within the configured provider ceiling. */
    fun effect(call: ToolingCall, arguments: JsonObject = JsonObject(emptyMap())): SafetyClass {
        val declared = DoorAuthority.effect(call, provider.safetyClass, callClasses, trustReadOnlyHint)
        val parameter = sqlArguments[call.name] ?: return declared
        val sql = (arguments[parameter] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: return declared
        val reads = declared.covers(SafetyClass.LiveRead) && DoorAuthority.readsOnly(sql)
        return if (reads) SafetyClass.LiveRead else declared
    }

    /**
     * The mandatory floor for every mount, self-governed or not. [bound] reads the call's environment binding;
     * a self-governed server and a call the operation gate admitted already classified their own.
     */
    internal fun productionAction(call: ToolingCall, arguments: JsonObject, bound: Boolean): ProductionAction {
        val ceiling = callClasses[call.name] ?: provider.safetyClass
        if (call.name in sqlArguments && ceiling.covers(SafetyClass.DataMigration)) {
            return ProductionAction.IrreversibleDatabaseMutation
        }
        val binding = if (bound || selfGoverned) arguments else JsonObject(emptyMap())
        return ProductionTargets.action(effect(call, arguments), binding, TargetLocality.Remote, call.name)
    }

    /** A read may be answered by another provider; a self-governed server's own read claim is Reaktor's word. */
    internal fun reads(call: ToolingCall, arguments: JsonObject): Boolean =
        SafetyClass.LiveRead.covers(effect(call, arguments)) || (selfGoverned && call.claims.readOnly == true)

    val id: String get() = provider.providerId
    /** Some servers already put their own name in front (`firebase_get_environment`); saying it twice helps nobody. */
    fun exposed(call: ToolingCall): String = if (prefix.isEmpty() || call.name.startsWith("${prefix}_")) call.name else "${prefix}_${call.name}"
}

/**
 * One MCP server in front of many.
 *
 * It lists from snapshots, so opening a session never waits for a provider to start, and a
 * provider that is down keeps its calls listed and says why it cannot answer them.
 */
class McpDoor(
    private val mounts: List<DoorMount>,
    private val snapshots: CallSnapshots,
    private val log: CallLog,
    private val caller: CallCaller,
    private val scope: CoroutineScope,
    private val version: String = "1",
    /** Called when the listed calls changed; a host with its own channel turns it into a notification. */
    private val onCallsChanged: () -> Unit = {},
    private val policy: DoorPolicy = DoorPolicy(),
    /** Absent in a host that has no operator face yet: a call that needs a person is then simply not made. */
    private val approvals: DoorApprovalStore? = null,
    private val workspace: String? = null,
    /** Things an agent should be able to tell a person, such as a provider list nobody has accepted yet. */
    private val notices: List<String> = emptyList(),
    /** Called when a call starts waiting for a person, so a host can put the question in front of one. */
    private val onApprovalNeeded: (DoorApproval) -> Unit = {},
) : McpMessageHandler {
    private class Built(val revision: String, val server: ReaktorMcpServer, val dropped: Map<String, String>, val offers: Map<String, List<Pair<DoorMount, ToolingCall>>>)

    @Volatile private var built: Built? = null
    /** A client that has not listed yet has nothing to be told about; announcing then is noise before the handshake is even done. */
    @Volatile private var listed = false
    private val refreshed = java.util.concurrent.ConcurrentHashMap<String, Long>()

    init {
        val active = mounts.filter { it.mode != DoorMode.Off }
        require(active.map(DoorMount::id).toSet().size == active.size) { "Two providers share an id" }
        val prefixes = active.map(DoorMount::prefix).filter(String::isNotEmpty)
        require(prefixes.toSet().size == prefixes.size) { "Two providers share a name prefix: $prefixes" }
    }

    override fun handle(body: String): JsonElement? {
        // Also before the first message of any kind: a client that calls without listing must still find the loopback providers.
        if (built == null || body.contains("\"tools/list\"") || body.contains("\"resources/list\"")) refreshCheap()
        return server().server.handle(body)?.let { ResultGate.rpc(it) }.also {
            if (body.contains("\"tools/list\"")) listed = true
        }
    }

    suspend fun handleSuspending(body: String): JsonElement? {
        if (built == null || body.contains("\"tools/list\"") || body.contains("\"resources/list\"")) refreshCheapAsync()
        return server().server.handleSuspending(body)?.let { ResultGate.rpc(it) }.also {
            if (body.contains("\"tools/list\"")) listed = true
        }
    }

    fun effect(name: String, arguments: JsonObject): SafetyClass? = listing().offers[name]?.first()?.let { (mount, call) -> mount.effect(call, arguments) }

    suspend fun callAdmitted(name: String, arguments: JsonObject): JsonObject =
        route(listing().offers[name] ?: error("No provider offers '$name'. provider.tools lists them."), arguments, admitted = true)

    private fun listing(): Built { if (built == null) refreshCheap(); return server() }

    /** Starts what is meant to be running; everything else waits for its first call. */
    fun open() {
        active().filter { it.mode == DoorMode.Running }.forEach { mount -> scope.launch { refresh(mount) } }
    }

    fun status(names: Boolean = false): JsonObject = buildJsonObject {
        val dropped = server().dropped
        putJsonArray("providers") {
            mounts.forEach { mount ->
                val snapshot = snapshots.read(mount.id)
                val state = mount.provider.state()
                addJsonObject {
                    put("id", mount.id)
                    put("title", mount.title)
                    put("mode", mount.mode.name)
                    put("prefix", mount.prefix)
                    put("availability", state.availability.name)
                    state.detail?.let { put("detail", it) }
                    put("calls", snapshot?.calls?.size ?: 0)
                    snapshot?.let { put("snapshotAgeSeconds", (System.currentTimeMillis() - it.fetchedAtEpochMillis) / 1000); put("digest", it.digest.take(12)) }
                    if (snapshot == null && mount.mode != DoorMode.Off) put("note", "No snapshot yet, so none of its calls are listed. Call reaktor_provider_refresh with this id once.")
                    if (state.availability == ProviderAvailability.Unavailable) mount.offlineHint?.let { put("hint", it) }
                    put("safety", mount.provider.safetyClass.name)
                    if (names) putJsonArray("names") { snapshot?.calls.orEmpty().forEach { add(JsonPrimitive(mount.exposed(it))) } }
                }
            }
        }
        if (dropped.isNotEmpty()) putJsonArray("hiddenByNameCollision") { dropped.forEach { (name, owner) -> addJsonObject { put("call", name); put("keptFrom", owner) } } }
        if (notices.isNotEmpty()) putJsonArray("notices") { notices.forEach { add(JsonPrimitive(it)) } }
        caller.seat?.let { put("seat", it) }
        policy.seat(caller.seat).operationPolicy().let { seat ->
            put("mayCauseWithoutAsking", seat.allow.name)
            put("mayCauseAfterApproval", seat.ask.name)
        }
    }

    suspend fun refresh(mount: DoorMount): CallCatalog {
        val catalog = mount.provider.catalog()
        refreshed[mount.id] = mount.provider.state().observedAtEpochMillis ?: System.currentTimeMillis()
        if (snapshots.write(catalog)) { built = null; if (listed) runCatching(onCallsChanged) }
        return catalog
    }

    private fun active() = mounts.filter { it.mode != DoorMode.Off }

    /** Loopback providers answer in milliseconds, so their listing is always current; a dead one costs the timeout once. */
    private fun refreshCheap() = runBlocking { refreshCheapAsync() }

    private suspend fun refreshCheapAsync() {
        active().filter { it.provider.cheap && it.mode != DoorMode.SnapshotOnly }.forEach { mount ->
            withTimeoutOrNull(CHEAP_REFRESH_MILLIS) { runCatchingCancellable { refresh(mount) } }
        }
    }

    private fun server(): Built {
        val catalogs = active().associateWith { snapshots.read(it.id) }
        val revision = sha256Hex(catalogs.entries.joinToString("|") { "${it.key.id}:${it.key.prefix}:${it.value?.digest}" })
        built?.takeIf { it.revision == revision }?.let { return it }

        val owners = linkedMapOf<String, MutableList<Pair<DoorMount, ToolingCall>>>()
        val dropped = linkedMapOf<String, String>()
        catalogs.forEach { (mount, catalog) ->
            catalog?.calls.orEmpty().forEach { call ->
                val name = mount.exposed(call)
                if (name in OWN_CALLS || !NAME.matches(name)) { dropped[name] = "the door"; return@forEach }
                val offers = owners.getOrPut(name) { mutableListOf() }
                // The first provider owns a name. A later one only stands in for it, and only for a read:
                // the desktop and the kernel answer the same questions, and either may be the one running.
                if (offers.isEmpty() || (offers.first().second.claims.readOnly == true && call.claims.readOnly == true)) offers += mount to call
                else dropped[name] = offers.first().first.id
            }
        }
        val tools = owners.map { (name, offers) ->
            val (mount, call) = offers.first()
            suspendingMcpTool(
                name = name,
                description = describe(mount, call),
                inputSchema = call.inputSchema,
                readOnly = call.claims.readOnly ?: false,
                idempotent = call.claims.idempotent ?: false,
                destructive = call.claims.destructive ?: true,
                openWorld = call.claims.openWorld ?: true,
                raw = true,
            ) { arguments -> route(offers, arguments) }
        }
        val resources = catalogs.flatMap { (mount, catalog) ->
            catalog?.resources.orEmpty().map { resource ->
                val readAsync: suspend () -> String = {
                    val body = mount.provider.read(resource.uri)
                    firstText(ResultGate.apply(body, policy.maxResultChars).result)
                }
                McpReadResource(
                    uri = resource.uri,
                    name = resource.name,
                    description = resource.description.orEmpty(),
                    mimeType = resource.mimeType ?: "application/json",
                    readSuspending = readAsync,
                    read = { runBlocking { readAsync() } },
                )
            }
        }.distinctBy(McpReadResource::uri)
        val server = ReaktorMcpServer("reaktor", version, instructions(catalogs), ownCalls() + tools.sortedBy(McpTool::name), resources, toolsListChanged = true)
        return Built(revision, server, dropped, owners).also { built = it }
    }

    private suspend fun route(
        offers: List<Pair<DoorMount, ToolingCall>>,
        arguments: JsonObject,
        admitted: Boolean = false,
    ): JsonObject {
        val reasons = mutableListOf<String>()
        for ((mount, call) in offers) {
            val target = OfferedCall(mount, call, arguments)
            if (mount.mode == DoorMode.SnapshotOnly) {
                target.record("unavailable", "snapshot-only")
                reasons += "${mount.title} is listed from its snapshot and is not set to run here."
            } else {
                val allowed = when (val admission = admit(target, admitted)) {
                    is ProviderAdmission.Stopped -> return admission.reply
                    is ProviderAdmission.Allowed -> admission
                }
                when (val attempt = attempt(target, allowed.receipt)) {
                    is Attempt.Answered -> return attempt.result

                    is Attempt.Failed -> {
                        reasons += attempt.reason
                        if (!attempt.another) break
                    }
                }
            }
        }
        val message = (reasons + "The call was not retried. reaktor_status shows every provider.").joinToString(" ")
        return ResultGate.apply(textResult(message, failed = true), policy.maxResultChars).result
    }

    /** A mutation goes to another provider only on proof the first never received it. */
    private suspend fun attempt(target: OfferedCall, receipt: String?): Attempt {
        val forwarded = runCatchingCancellable { forward(target, receipt) }
        val failure = forwarded.exceptionOrNull() ?: return Attempt.Answered(forwarded.getOrThrow())
        if (failure !is Exception) throw failure
        val reason = failure.message ?: failure::class.simpleName.orEmpty()
        target.record("unavailable", reason)
        val unanswered = "${target.mount.title} could not answer ${target.call.name}: $reason"
        val message = listOfNotNull(unanswered, target.mount.offlineHint)
        val unsent = failure is Unavailable && failure.notExecuted
        return Attempt.Failed(message.joinToString(" "), unsent || target.mount.reads(target.call, target.arguments))
    }

    private suspend fun admit(target: OfferedCall, admitted: Boolean): ProviderAdmission {
        val governed = !admitted
        val decision =
            if (governed) DoorAuthority.decide(target.effect, policy.seat(caller.seat)) else DoorDecision.Allowed
        if (decision is DoorDecision.Refused) return refused(target, decision)
        val action = target.mount.productionAction(target.call, target.arguments, governed)
        if (MandatoryProductionRedList.requiresPresence(action)) {
            val reason = "This production action requires verified presence. " +
                "Use an owner operation that verifies human presence."
            target.record("refused", reason)
            return ProviderAdmission.Stopped(textResult(reason, failed = true))
        }
        return when (decision) {
            DoorDecision.Allowed -> ProviderAdmission.Allowed("admitted by the operation gate".takeIf { admitted })
            is DoorDecision.Ask -> review(target)
            is DoorDecision.Refused -> refused(target, decision)
        }
    }

    private fun refused(target: OfferedCall, decision: DoorDecision.Refused): ProviderAdmission {
        target.record("refused", "${target.effect.name}: ${decision.reason}")
        val reason = "Not done. ${target.label} would cause ${target.effect.name}, and ${decision.reason}."
        return ProviderAdmission.Stopped(textResult(reason, failed = true))
    }

    private suspend fun review(target: OfferedCall): ProviderAdmission {
        val binding = DoorApprovalBinding(
            caller.seat, target.mount.id, target.call.name, target.effect, target.arguments, caller = caller,
        )
        approvals?.spend(binding)?.let { return ProviderAdmission.Allowed("approval ${it.id} by ${it.decidedBy}") }
        approvals?.denied(binding)?.let {
            target.record("denied", "approval ${it.id} denied by ${it.decidedBy}")
            val reason = "A person denied this call (approval ${it.id}). Do not ask again with the same arguments."
            return ProviderAdmission.Stopped(textResult(reason, failed = true))
        }
        val before = approvals?.waiting()?.map(DoorApproval::id).orEmpty()
        val waiting = approvals?.request(binding)
        if (waiting != null && waiting.id !in before) runCatchingCancellable { onApprovalNeeded(waiting) }
        target.record("approval-required", listOfNotNull(target.effect.name, waiting?.id).joinToString(" "))
        if (waiting == null) {
            val reason = "Not done. ${target.label} would cause ${target.effect.name} and needs a person's approval. " +
                "This host has no way to ask for one."
            return ProviderAdmission.Stopped(textResult(reason, failed = true))
        }
        val details = approvalNeeded(waiting, workspace)
        val reply = textResult(details.toString(), failed = true)
        return ProviderAdmission.Stopped(JsonObject(reply + ("structuredContent" to details)))
    }

    private suspend fun forward(target: OfferedCall, receipt: String?): JsonObject {
        val mount = target.mount
        val outcome = mount.provider.call(CallRequest(mount.id, target.call.name, target.arguments, caller))
        val gated = ResultGate.apply(outcome.result, policy.maxResultChars)
        val detail = listOfNotNull(
            target.effect.name, receipt,
            gated.redactions.takeIf { it > 0 }?.let { "$it credential-shaped value(s) withheld" },
            "cut".takeIf { gated.truncated },
        ).joinToString("; ")
        target.record(if (outcome.failed) "failed" else "ok", detail)
        if (!mount.provider.cheap && refreshed[mount.id] == null) {
            scope.launch { runCatchingCancellable { refresh(mount) } }
        }
        return gated.result
    }

    private inner class OfferedCall(val mount: DoorMount, val call: ToolingCall, val arguments: JsonObject) {
        private val started = System.nanoTime()
        val effect by lazy { mount.effect(call, arguments) }
        val label get() = "${mount.title} ${call.name}"

        fun record(result: String, detail: String) {
            val elapsed = (System.nanoTime() - started) / 1_000_000
            log.record(mount.id, call.name, arguments, elapsed, result, detail)
        }
    }

    private sealed interface ProviderAdmission {
        data class Allowed(val receipt: String? = null) : ProviderAdmission
        data class Stopped(val reply: JsonObject) : ProviderAdmission
    }

    private sealed interface Attempt {
        class Answered(val result: JsonObject) : Attempt
        class Failed(val reason: String, val another: Boolean) : Attempt
    }

    private fun ownCalls(): List<McpTool> = listOf(
        McpTool("reaktor_status", "Which providers sit behind this server, whether each is running, how old its listing is, and what to start when one is down.",
            objectSchema(mapOf("names" to buildJsonObject { put("type", "boolean"); put("description", "Also list each provider's call names") })), readOnly = true, idempotent = true) { arguments ->
            status((arguments["names"] as? JsonPrimitive)?.content == "true")
        },
        suspendingMcpTool(
            "reaktor_provider_refresh",
            "Start one provider and read its calls again. Needed once for a provider that has never run here; its calls appear in the listing afterwards.",
            objectSchema(mapOf("provider" to stringSchema("Provider id from reaktor_status")), listOf("provider")),
            readOnly = false,
            idempotent = true,
        ) { arguments ->
            val id = (arguments["provider"] as? JsonPrimitive)?.contentOrNull ?: error("provider is required")
            val mount = active().firstOrNull { it.id == id } ?: error("No provider '$id'. reaktor_status lists them.")
            val catalog = refresh(mount)
            buildJsonObject {
                put("provider", id); put("calls", catalog.calls.size); put("digest", catalog.digest.take(12))
                put("names", JsonArray(catalog.calls.map { JsonPrimitive(mount.exposed(it)) }))
            }
        },
    )

    private fun describe(mount: DoorMount, call: ToolingCall): String {
        val text = call.description?.trim().orEmpty()
        val label = if (mount.prefix.isEmpty()) text else "[${mount.title}] $text"
        return if (label.length <= MAX_DESCRIPTION) label else label.take(MAX_DESCRIPTION - 1) + "…"
    }

    private fun instructions(catalogs: Map<DoorMount, CallCatalog?>): String = buildString {
        append("One server for this workspace's tools. Providers: ")
        append(catalogs.entries.joinToString("; ") { (mount, catalog) ->
            "${mount.title} (${catalog?.calls?.size ?: 0} calls" + (if (mount.prefix.isEmpty()) "" else ", names start ${mount.prefix}_") +
                (if (mount.provider.cheap) "" else ", starts on first use") + ")"
        })
        append(". When a call says its provider is offline, reaktor_status says what to start.")
        notices.forEach { append(' ').append(it) }
    }

    private companion object {
        const val CHEAP_REFRESH_MILLIS = 2_500L
        const val MAX_DESCRIPTION = 1_900
        val OWN_CALLS = setOf("reaktor_status", "reaktor_provider_refresh")
        val NAME = Regex("[a-zA-Z0-9_-]{1,100}")

        fun firstText(result: JsonObject): String {
            val content = (result["contents"] as? JsonArray)?.firstOrNull() as? JsonObject
            return (content?.get("text") as? JsonPrimitive)?.contentOrNull ?: result.toString()
        }
    }
}
