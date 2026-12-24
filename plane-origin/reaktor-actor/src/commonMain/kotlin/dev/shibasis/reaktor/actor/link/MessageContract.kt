package dev.shibasis.reaktor.actor.link

import dev.shibasis.reaktor.actor.ActorAddress
import dev.shibasis.reaktor.actor.ActorRef
import dev.shibasis.reaktor.actor.Reply
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration

/** Bound once per authenticated connection. Delimiters in keys and namespaces have no routing meaning. */
@Serializable
data class ScopedAddress(
    val scope: String,
    val graph: String,
    val namespace: String,
    val key: String,
    val epoch: Long,
    val contract: String,
) {
    init {
        require(scope.isNotBlank() && graph.isNotBlank() && key.isNotBlank() && contract.isNotBlank())
    }

    val address: ActorAddress get() = ActorAddress(graph, key, namespace)

    internal fun encode(): ByteArray = Json.encodeToString(ScopedAddress.serializer(), this).encodeToByteArray()
}

/**
 * Only the request DTO and its answer cross the link. The host reattaches a fresh local reply token.
 * Use a sealed request and response for actors with multiple operations.
 */
class MessageContract<M : Any, Q : Any, A>(
    val name: String,
    private val request: KSerializer<Q>,
    private val answer: KSerializer<A>,
    private val extract: (M) -> Q,
    private val attach: (Q, Reply<A>?) -> M,
    private val reply: (M) -> Reply<A>?,
) {
    internal fun encode(message: M, token: Reply<*>?): ByteArray {
        require(reply(message) === token) { "The request must carry exactly the supplied reply" }
        return Json.encodeToString(request, extract(message)).encodeToByteArray()
    }

    internal fun complete(message: M, payload: ByteArray) {
        val value = Json.decodeFromString(answer, payload.decodeToString(throwOnInvalidSequence = true))
        requireNotNull(reply(message)).complete(value)
    }

    internal suspend fun deliver(target: ActorRef<M>, frame: Invocation, timeout: Duration): ByteArray {
        val dto = Json.decodeFromString(request, frame.bytes.decodeToString(throwOnInvalidSequence = true))
        fun message(token: Reply<A>?): M = attach(dto, token).also {
            require(reply(it) === token) { "Request and reply mode disagree" }
        }
        if (!frame.ask) {
            target.send(message(null))
            return byteArrayOf()
        }
        val result = target.ask<A>(timeout) { message(it) }
        return Json.encodeToString(answer, result).encodeToByteArray()
    }
}

internal class Invocation(val bytes: ByteArray, val ask: Boolean)
