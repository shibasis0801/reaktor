package dev.shibasis.reaktor.service.contract.stream

import dev.shibasis.reaktor.service.Callers
import dev.shibasis.reaktor.service.Request
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.contract.Exchange
import dev.shibasis.reaktor.service.contract.Family
import dev.shibasis.reaktor.service.contract.Interceptor
import dev.shibasis.reaktor.service.contract.Metadata
import dev.shibasis.reaktor.service.contract.Next
import dev.shibasis.reaktor.service.contract.Position
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.Side
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Produced by a server authenticator. No wire header or request attribute is a principal. */
data class ServicePrincipal(val id: String, val permissions: Set<String> = emptySet()) {
    init {
        require(id.isNotBlank())
    }
}

enum class StreamEvent { Input, Output, Completed, Failed }

/** Authentication precedes request collection. Metering follows each direction through completion or cancellation. */
class StreamInterceptor(
    private val authenticate: suspend (Exchange<*, *>) -> ServicePrincipal? = { null },
    private val meter: (Exchange<*, *>, StreamEvent) -> Unit = { _, _ -> },
) : Interceptor {
    override val position: Int get() = Position.Security
    override val families = setOf(Family.Call, Family.Stream, Family.ClientStream, Family.BidiStream)

    @Suppress("UNCHECKED_CAST")
    override suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R {
        try {
            if (exchange.side == Side.Server) {
                authenticate(exchange)?.let { exchange.principal = it }
            } else {
                exchange.metadata[Metadata.Traceparent] = exchange.call.trace.traceparent
            }
            val input = exchange.request
            if (input is Flow<*>) {
                exchange.request = input.onEach { meter(exchange, StreamEvent.Input) } as In
            } else {
                meter(exchange, StreamEvent.Input)
            }
            val answer = next(exchange)
            if (answer is Flow<*>) {
                return answer.onEach { meter(exchange, StreamEvent.Output) }
                    .onCompletion { cause ->
                        meter(exchange, if (cause == null) StreamEvent.Completed else StreamEvent.Failed)
                    } as R
            }
            meter(exchange, StreamEvent.Output)
            meter(exchange, StreamEvent.Completed)
            return answer
        } catch (failure: Throwable) {
            meter(exchange, StreamEvent.Failed)
            throw failure
        }
    }
}

internal fun Exchange<*, *>.authorize() {
    verifyAccess()
    (request as? Request)?.attributes?.apply {
        remove(ServiceCall.AccessAttribute)
        putAll(this@authorize.attributes)
    }
}

private fun Exchange<*, *>.verifyAccess() {
    val access = operation?.service?.access ?: return
    val callers = access.operations[name] ?: access.callers
    // Retain an authenticated identity for replay isolation on public operations too.
    if (principal == null) principal = authorizedSubject()
    if (callers == null || callers == Callers.Everyone) return
    val user = principal ?: throw Rejected(401, "Authentication required for $subject")
    if (callers is Callers.Holding && callers.permission !in user.permissions) {
        throw Rejected(403, "Permission denied for $subject")
    }
}

private fun Exchange<*, *>.authorizedSubject(): ServicePrincipal? {
    val recorded = attributes[ServiceCall.AccessAttribute] as? String ?: return null
    val record = runCatching { Json.parseToJsonElement(recorded) as? JsonObject }.getOrNull() ?: return null
    if ((record["allowed"] as? JsonPrimitive)?.booleanOrNull != true) return null
    if (record["relation"] != JsonPrimitive("can_invoke")) return null
    if (record["object"] != JsonPrimitive("operation:$contract.$name")) return null
    val subject = (record["subject"] as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) ?: return null
    val access = operation?.service?.access ?: return null
    val target = access.operations[name] ?: access.callers
    val permissions = setOfNotNull((target as? Callers.Holding)?.permission)
    return ServicePrincipal(subject, permissions)
}
