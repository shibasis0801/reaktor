package dev.shibasis.reaktor.work.graph.privacy

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.BudgetExceeded
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Refusal
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.View
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.Write
import dev.shibasis.reaktor.work.graph.blockedGrant
import dev.shibasis.reaktor.work.graph.within

/** Each operation rechecks the entire grant chain. Missing and inaccessible elements have the same result. */
class ScopedReadView internal constructor(
    private val store: Store,
    private val actor: WorkId,
    private val grant: WorkId,
    private val scope: WorkId,
) {
    operator fun get(id: WorkId): Element? = authorized()?.readVisible(id)

    private fun Snapshot.readVisible(id: WorkId): Element? = this[id]?.takeIf { visible(id, it) }?.detached()

    /** Authorize and read the exact publication in one snapshot, even if a newer grant is already live. */
    internal fun readAt(id: WorkId, revision: Long, head: String): Element? {
        val at = authorized() ?: return null
        if (at.revision != revision || at.journalDigest != head) return null
        return at.readVisible(id)
    }

    fun elements(): List<Write> {
        val at = authorized() ?: return emptyList()
        return at.elements().filter { (id, element) -> at.visible(id, element) }
            .map { (id, element) -> Write(id, element.detached()) }.toList()
    }

    /** A restored vault backup cannot reopen a record once the graph has a tombstone. */
    fun sealedDigest(id: WorkId): String? {
        val at = authorized() ?: return null
        val record = at[id] as? Record ?: return null
        if (record.payload != SealedPayload || !at.visible(id, record)) return null
        return record.digest.takeIf { at.deletionReceipt(id) == null }
    }

    private fun Snapshot.visible(id: WorkId, element: Element): Boolean =
        within(if (element is Scope) id else element.scope, scope)

    private fun authorized(): Snapshot? {
        val now = store.advanceClock(store.schedulerTime(store.observedTime))
        val at = store.snapshot()
        val authority = at[grant] as? Grants ?: return null
        if (authority.grantee != actor || at[actor] !is Actor || at[scope] !is Scope) return null
        return try {
            at.takeIf { View(it, now, store.budget, store.rules).blockedGrant(grant, scope) == null }
        } catch (_: BudgetExceeded) {
            null
        } catch (_: Refusal) {
            null
        }
    }

    /** Never share a mutable backing collection (especially grant rights) with an untrusted reader. */
    private fun Element.detached(): Element = WorkGraphJson.decodeFromString(
        Element.serializer(),
        WorkGraphJson.encodeToString(Element.serializer(), this),
    )
}
