package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.core.identity.stableUuid
import kotlin.js.JsExport
import kotlin.reflect.KClass
import kotlin.uuid.Uuid

@JsExport
data class ActorAddress(
    val graphId: String,
    val key: String,
    val namespace: String = "",
) {
    override fun toString(): String =
        if (namespace.isEmpty()) "$graphId/$key" else "$graphId/$namespace/$key"
}

data class ActorKey<M : Any>(
    val name: String,
    val messageType: KClass<M>,
    val namespace: String = "",
) {
    val qualifiedName: String =
        if (namespace.isEmpty()) name else "$namespace/$name"

    val nodeId: Uuid = stableActorUuid(qualifiedName)
    val storeName: String = stableActorStoreName(qualifiedName)
}

@JsExport.Ignore
inline fun <reified M : Any> actorKey(
    name: String,
    namespace: String = "",
): ActorKey<M> = ActorKey(name, M::class, namespace)

/**
 * The object-store name an actor keeps its state under. Characters that are safe in a store name
 * pass through; everything else — the `/` joining a namespace to a name included — is
 * percent-encoded as UTF-8. Flattening them to `_` made `chat/outbox` and `chat_outbox` share one
 * store, so two different actors read and overwrote each other's state.
 */
internal fun stableActorStoreName(name: String): String = buildString(STORE_PREFIX.length + name.length) {
    append(STORE_PREFIX)
    var index = 0
    while (index < name.length) {
        val runEnd = unsafeRunEnd(name, index)
        if (runEnd == index) {
            append(name[index])
            index += 1
        } else {
            name.substring(index, runEnd).encodeToByteArray().forEach { byte -> appendPercentEncoded(byte) }
            index = runEnd
        }
    }
}

private fun unsafeRunEnd(name: String, from: Int): Int {
    var end = from
    while (end < name.length && !name[end].isStoreSafe()) end += 1
    return end
}

private fun Char.isStoreSafe(): Boolean = isLetterOrDigit() || this in STORE_SAFE_PUNCTUATION

private fun StringBuilder.appendPercentEncoded(byte: Byte) {
    val value = byte.toInt() and 0xFF
    append('%')
    append(HEX_DIGITS[value ushr 4])
    append(HEX_DIGITS[value and 0x0F])
}

private const val STORE_PREFIX = "actors/"
private const val STORE_SAFE_PUNCTUATION = "._-:"
private const val HEX_DIGITS = "0123456789ABCDEF"
private const val ACTOR_NAMESPACE = "reaktor.actor:"

/** The node id of the actor named [name]: the core stable id in the actor namespace, as first persisted. */
internal fun stableActorUuid(name: String): Uuid = stableUuid(ACTOR_NAMESPACE, name)
