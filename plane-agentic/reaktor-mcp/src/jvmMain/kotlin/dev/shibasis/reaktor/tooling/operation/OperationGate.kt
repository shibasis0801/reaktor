package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.tooling.mcp.door.ResultGate
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.service.contract.Call
import dev.shibasis.reaktor.service.contract.ContractDrift
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Family
import dev.shibasis.reaktor.service.contract.Interceptor
import dev.shibasis.reaktor.service.contract.Next
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import dev.shibasis.reaktor.service.contract.Position
import dev.shibasis.reaktor.service.contract.Side
import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.service.contract.reject
import dev.shibasis.reaktor.telemetry.export.ClientOperationContext
import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.RunId
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.kernel.KernelApi
import dev.shibasis.reaktor.tooling.mcp.door.CallerProof
import dev.shibasis.reaktor.tooling.mcp.door.DoorAuthority
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.safety
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.tracing.Span
import io.opentelemetry.kotlin.tracing.StatusData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.ConcurrentHashMap

@OptIn(ExperimentalApi::class)
class OperationGate internal constructor(
    private val authority: OperationAuthority,
    private val json: Json,
    private val skipAllowedRunReceiptFor: Set<OperationId>,
    private val resolve: (OperationId) -> Entry?,
) : Interceptor {
    private val replies = CallReplays(REPLAY_LIMIT, authority.log?.replayDirectory)
    private val liveRuns = ConcurrentHashMap.newKeySet<RunId>()

    fun hasLiveRuns(): Boolean = liveRuns.isNotEmpty()

    fun hasLiveRun(id: RunId): Boolean = id in liveRuns

    interface Classifier {
        fun effect(operation: String, arguments: JsonObject, caller: CallCaller): SafetyClass
        suspend fun ownPlan(operation: String, arguments: JsonObject, caller: CallCaller): Boolean = false
        fun person(operation: String, arguments: JsonObject, caller: CallCaller): Boolean = false
        fun confirmationPhrase(operation: String, arguments: JsonObject, caller: CallCaller): String? = null
        fun productionAction(operation: String, arguments: JsonObject, caller: CallCaller): ProductionAction =
            ProductionAction.Ordinary
    }

    override val position: Int get() = Position.Security
    override val sides: Set<Side> get() = setOf(Side.Server)
    override val families: Set<Family> get() = setOf(Family.Call)

    @Suppress("UNCHECKED_CAST")
    override suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R {
        val operation = exchange.operation as? Call<In, R> ?: return next(exchange)
        val caller = exchange.attributes[CallerAttribute] as? CallCaller ?: reject<Outcome>(
            Outcome.Refused(operation.effect.safety, "The connection has no authenticated caller"),
            403, "Authenticated caller required",
        )
        if (exchange.contract == KernelApi.Id && exchange.name == "invoke") return next(exchange)
        val id = exchange.operationId()
        val arguments = json.encodeToJsonElement(operation.request, exchange.request).jsonObject
        val entry = projectedEntry(id, operation, resolve(id)) { call, _ ->
            exchange.attributes[CallAttribute] = call
            exchange.attributes.remove(PROOF_ATTRIBUTE)
            json.encodeToJsonElement(operation.response, next(exchange))
        }
        val invocation = Invocation(id, arguments, caller, exchange.attributes[RequestIdAttribute] as? String)
        val proof = exchange.attributes[PROOF_ATTRIBUTE] as? CallerProof ?: CallerProof.UnsignedAgent
        return decode(operation, invoke(invocation, entry, proof))
    }

    internal fun projectedEntry(
        id: OperationId,
        operation: Call<*, *>,
        fallback: Entry?,
        execute: suspend (OperationCall, JsonObject) -> JsonElement,
    ): Entry {
        val subject = operation.request.descriptor.subject()
        val provider = fallback?.catalog?.provider ?: id.domain
        val effect = operation.effect.safety.raisedBy(fallback?.catalog?.effect ?: SafetyClass.ReadOnly)
        val descriptor = CatalogEntry(id, operation.summary, effect, provider, subject)
        val rules = projectedRules(operation, fallback?.rules)
        return Entry(descriptor, {
            OperationDescriptor(
                id, operation.summary, effect, provider, operation.request.descriptor.jsonSchema(),
                operation.response.descriptor.jsonSchema(), subject,
            )
        }, rules, execute)
    }

    private fun projectedRules(operation: Call<*, *>, fallback: CallRules?): CallRules {
        val classifier = operation.service as? Classifier
        val name = operation.name
        return CallRules(
            effect = { args, caller ->
                val contractEffect = classifier?.effect(name, args, caller) ?: SafetyClass.ReadOnly
                val fallbackEffect = fallback?.effect?.invoke(args, caller) ?: SafetyClass.ReadOnly
                contractEffect.raisedBy(fallbackEffect)
            },
            ownPlan = { args, caller ->
                classifier?.ownPlan(name, args, caller) ?: fallback?.ownPlan?.invoke(args, caller) ?: false
            },
            confirmationPhrase = { args, caller ->
                classifier?.confirmationPhrase(name, args, caller) ?: fallback?.confirmationPhrase?.invoke(args, caller)
            },
            person = { args, caller ->
                classifier?.person(name, args, caller) == true || fallback?.person?.invoke(args, caller) == true
            },
            productionAction = { args, caller ->
                val action = classifier?.productionAction(name, args, caller) ?: ProductionAction.Ordinary
                if (action == ProductionAction.Ordinary) {
                    fallback?.productionAction?.invoke(args, caller) ?: ProductionAction.Ordinary
                } else {
                    action
                }
            },
        )
    }

    private fun Exchange<*, *>.operationId(): OperationId =
        if (contract == KernelApi.Id && name in setOf("catalog", "describe")) {
            OperationId("operation.$name")
        } else {
            OperationId("${contract.substringAfterLast('.')}.$name")
        }

    private fun <R> decode(operation: Call<*, R>, outcome: Outcome): R = when (outcome) {
        is Outcome.Completed -> json.decodeFromJsonElement(operation.response, outcome.result)

        is Outcome.ApprovalRequired -> reject<Outcome>(outcome, 409, "Approval required")

        is Outcome.Denied -> reject<Outcome>(outcome, 403, "Approval denied")

        is Outcome.Refused -> reject<Outcome>(outcome, 403, outcome.reason)

        is Outcome.Failed -> when (outcome.code) {
            "invalid-arguments" -> reject<Outcome>(outcome, 400, outcome.message)
            "outcome-unknown" -> throw OutcomeUnknown(outcome.message)
            "contract-drift" -> throw ContractDrift(outcome.message, 502)
            else -> throw Unavailable(outcome.message)
        }
    }

    internal suspend fun invoke(
        invocation: Invocation,
        entry: Entry? = resolve(invocation.operation),
        proof: CallerProof = CallerProof.UnsignedAgent,
    ): Outcome {
        val telemetry = authority.telemetry ?: return execute(invocation, entry, proof, null)
        return telemetry.traceAsync(
            invocation.operation.value,
            buildMap {
                put("reaktor.operation.id", invocation.operation.value)
                put("reaktor.operation.effect", "unknown")
                invocation.caller.seat?.let { put("reaktor.operation.seat", it) }
                invocation.caller.runId?.let { put("reaktor.caller.run_id", it) }
            },
        ) {
            val span = currentCoroutineContext()[ClientOperationContext]?.span
            traceCall(span) { execute(invocation, entry, proof, span) }
        }
    }

    private suspend fun traceCall(span: Span?, call: suspend () -> Outcome): Outcome = try {
        runCatchingCancellable { call().also { span?.disposition(it) } }
            .onFailure { span?.setStringAttribute("reaktor.operation.outcome", "failed") }
            .getOrThrow()
    } catch (cancelled: CancellationException) {
        span?.setStringAttribute("reaktor.operation.outcome", "cancelled")
        throw cancelled
    }

    private fun Span.disposition(outcome: Outcome) {
        val label = when (outcome) {
            is Outcome.Completed -> "completed"
            is Outcome.Failed -> "failed"
            is Outcome.ApprovalRequired -> "approval-required"
            is Outcome.Denied -> "denied"
            is Outcome.Refused -> "refused"
        }
        setStringAttribute("reaktor.operation.outcome", label)
        if (outcome is Outcome.Failed || outcome is Outcome.Denied || outcome is Outcome.Refused) {
            setStatus(StatusData.Error(label))
        }
    }

    private suspend fun execute(invocation: Invocation, entry: Entry?, proof: CallerProof, span: Span?): Outcome {
        if (entry == null) return UnknownOperation.refusal(invocation.operation)
        val catalog = entry.catalog
        val log = OperationAudit(authority, invocation, catalog)
        val call = runCatchingCancellable {
            ProductionPresence.enforce(entry.rules.classify(invocation, catalog.effect))
        }.getOrElse {
            return log.record(Outcome.Failed(it.message ?: "Could not classify ${catalog.id}"))
        }
        span?.setStringAttribute("reaktor.operation.provider", catalog.provider)
        span?.setStringAttribute("reaktor.operation.effect", call.effect.name)
        log.enforcedRefusal(call.effect)?.let { return log.record(it) }
        val dispatch = Dispatch(call, entry, proof, log, span)
        val replay = replayKey(call, catalog) ?: return dispatch().outcome
        val policy = authority.policy.seat(invocation.caller.seat).operationPolicy()
        if (policy.assess(call.effect, call.action) == Access.Refused) {
            return log.record(Outcome.Refused(call.effect, "This seat may not cause ${call.effect.name}"))
        }
        return when (val reservation = replies.reserve(replay.first, replay.second)) {
            CallReplays.Reservation.Conflict -> log.record(reusedRequestId(invocation))

            is CallReplays.Reservation.Replayed -> {
                span?.setBooleanAttribute("reaktor.operation.replayed", true)
                reservation.outcome.await()
            }

            is CallReplays.Reservation.Owned -> owned(reservation.key, dispatch)
        }
    }

    /** Settles the reserved id exactly once: kept when dispatch began, freed only before dispatch. */
    private suspend fun owned(key: CallReplays.Key, dispatch: Dispatch): Outcome {
        var settled = false
        try {
            val dispatched = dispatch(key)
            val terminal = if (dispatched.executed) {
                replies.complete(key, dispatched.outcome)
            } else {
                replies.release(key, dispatched.outcome)
                dispatched.outcome
            }
            settled = true
            return terminal
        } finally {
            if (!settled) replies.interrupt(key, interrupted(key))
        }
    }

    private inner class Dispatch(
        private val call: BoundCall,
        private val entry: Entry,
        private val proof: CallerProof,
        private val log: OperationAudit,
        private val span: Span?,
    ) {
        suspend operator fun invoke(key: CallReplays.Key? = null): Dispatched {
            val receipts = CallReceipts(authority, call, entry.catalog, liveRuns::add)
            return try {
                when (val admission = admit(call, entry, receipts, proof)) {
                    is Admission.Stopped -> Dispatched(log.record(admission.outcome), executed = false)

                    is Admission.Allowed -> {
                        receipts.runId?.let { span?.setStringAttribute("reaktor.run.id", it.value) }
                        if (key != null) {
                            replies.begin(key)?.let { previous ->
                                receipts.finish(dev.shibasis.reaktor.tooling.RunStatus.Failed)
                                return Dispatched(log.record(previous), executed = false)
                            }
                        }
                        val outcome = CallExecution(entry, receipts).run(call.invocation, admission)
                        Dispatched(log.record(outcome, call, admission), executed = true)
                    }
                }
            } finally {
                receipts.tracked?.let(liveRuns::remove)
            }
        }
    }

    private class Dispatched(val outcome: Outcome, val executed: Boolean)

    private fun reusedRequestId(invocation: Invocation) = Outcome.Failed(
        "Request id ${invocation.requestId} already names a different ${invocation.operation} call. " +
            "Reuse a request id only to retry identical arguments.",
        "invalid-arguments",
    )

    private fun interrupted(key: CallReplays.Key) = Outcome.Failed(
        "The first call with request id ${key.requestId} ended before it answered. Inspect its run before retrying.",
        "outcome-unknown",
    )

    private fun replayKey(call: BoundCall, catalog: CatalogEntry): Pair<CallReplays.Key, String>? {
        val invocation = call.invocation
        val requestId = invocation.requestId ?: return null
        if (call.effect == SafetyClass.ReadOnly && call.action == ProductionAction.Ordinary) return null
        val digest = DoorAuthority.fingerprint(
            invocation.caller.seat, catalog.provider, catalog.id.value, invocation.arguments,
        )
        return CallReplays.Key(invocation.caller, requestId) to digest
    }

    private suspend fun admit(call: BoundCall, entry: Entry, receipts: CallReceipts, proof: CallerProof): Admission =
        runCatchingCancellable {
            val admission = CallAdmission(authority, call, entry, receipts).decide(proof)
            if (admission is Admission.Allowed) {
                if (admission.approval == null && entry.catalog.id !in skipAllowedRunReceiptFor) receipts.begin()
                receipts.logStart()
            }
            admission
        }.getOrElse { failure ->
            val reason = ResultGate.text(failure.message ?: failure::class.simpleName.orEmpty())
            System.err.println("[operation-gate] admit failed for ${entry.catalog.id}: $reason")
            val message = "Could not authorize ${entry.catalog.id} or start its run receipt: $reason"
            Admission.Stopped(Outcome.Failed(message))
        }

    internal class Entry(
        val catalog: CatalogEntry,
        val describe: suspend () -> OperationDescriptor,
        val rules: CallRules,
        val execute: suspend (OperationCall, JsonObject) -> JsonElement,
    )

    @Suppress("PropertyName") // Public attribute names used by the graph adapters.
    companion object {
        const val CallerAttribute = "forward.reaktor.operation.caller"
        const val RequestIdAttribute = "forward.reaktor.operation.request_id"
        const val CallAttribute = "reaktor.operation.call"
        internal const val PROOF_ATTRIBUTE = "reaktor.operation.submitted_presence"
        private const val REPLAY_LIMIT = 256
    }
}

/** How an owner refuses an operation it does not serve, so a client can tell an older owner from a failed call. */
object UnknownOperation {
    const val CODE = "unknown_operation"
    const val PREFIX = "Unknown operation"

    fun refusal(id: OperationId): Outcome.Failed = Outcome.Failed("$PREFIX $id. operation.catalog lists them.", CODE)

    /** True for this refusal, including the message alone, which owners sent before the code existed. */
    fun matches(outcome: Outcome): Boolean =
        outcome is Outcome.Failed && (outcome.code == CODE || outcome.message.startsWith(PREFIX))
}
