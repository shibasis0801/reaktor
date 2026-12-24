package dev.shibasis.reaktor.work.graph.privacy

import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.WorkId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** The journal commits to a vault envelope. Neither its bytes nor its private salt enter a snapshot. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.privacy.PrivatePayload")
sealed interface PrivatePayload

@Serializable
@SerialName("sealed")
data object SealedPayload : PrivatePayload

/** A separate immutable record repeats the original digest and links to the sealed record. */
@Serializable
@SerialName("tombstone")
data class DigestTombstone(val target: WorkId) : PrivatePayload

/** Evidence of the vault owner's deletion assertion. The verifier must pin the journal head independently. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.privacy.DeletionReceipt")
data class DeletionReceipt(val id: WorkId, val target: WorkId, val digest: String, val at: Long) {
    fun verify(entries: Iterable<JournalEntry>, trustedHead: String) {
        val replay = Store.replay(entries)
        check(replay.journalDigest == trustedHead && replay.deletionReceipt(target) == this) {
            "Unverified deletion receipt"
        }
    }
}

fun Snapshot.deletionReceipt(target: WorkId): DeletionReceipt? =
    referencesTo(target).firstNotNullOfOrNull { id ->
        val record = this[id] as? Record ?: return@firstNotNullOfOrNull null
        if (record.payload == DigestTombstone(target)) DeletionReceipt(id, target, record.digest, record.at) else null
    }

/** Validate against the current head on admission and independently on replay, including duplicate deletions. */
internal fun Snapshot.validPrivateWrite(
    id: WorkId,
    record: Record,
    actor: WorkId,
    now: Long,
    writeCount: Int,
): Boolean {
    if (actor != Store.ENGINE || record.source != actor || record.at != now) return false
    if (this[id] != null || this[record.scope] !is Scope || writeCount != 1) return false
    val marker = record.payload as? DigestTombstone ?: return record.payload == SealedPayload
    val original = this[marker.target] as? Record ?: return false
    return original.payload == SealedPayload && original.scope == record.scope &&
        original.digest == record.digest && deletionReceipt(marker.target) == null
}
