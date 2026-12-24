@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.conductor.workspace.facets

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.PlanDocument
import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.plan.PlanEntry
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLease
import dev.shibasis.reaktor.conductor.workspace.plan.PlanVocabulary
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.facets.Head")
private data class Head(val index: WorkId, val revision: Long, val text: WorkId? = null)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.facets.Index")
private data class Index(val document: PlanDocument, val rows: List<WorkId>)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.facets.Holder")
private data class Holder(val by: BoardActor, val takenAt: Long, val expiry: WorkId)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.facets.Item")
private data class Item(val metadata: PlanItem, val entry: PlanEntry, val holder: Holder?)

/** The lease target remains immutable during metadata edits, so editing a note cannot invalidate a receipt. */
internal class PlanRows(private val graph: WorkGraph, private val scope: WorkId) {
    private val before = graph.store.snapshot()
    private val changes = linkedMapOf<WorkId, Subject>()

    private fun row(address: String, extent: JsonElement): WorkId {
        val found = before.subjectsAt(address).filter { it.second.belongs(scope) }.iterator()
        val id = if (found.hasNext()) found.next().first else graph.store.allocate()
        check(!found.hasNext()) { "Multiple plan facets for $address" }
        val value = Subject(Kind.STATE, address, PlanVocabulary, "Item", extent, scope, address = address)
        if (before[id] != value) changes[id] = value
        return id
    }

    fun write(id: WorkId, document: PlanDocument): Map<WorkId, Subject> {
        val plan = document.metadata
        val items = plan.items.map { item ->
            val entry = document.entries.getValue(item.id)
            val holder = item.lease?.let {
                Holder(it.by, it.takenAt, row(expiryAddress(entry), JsonPrimitive(it.expiresAt)))
            }
            val data = Item(item.copy(lease = null), entry, holder)
            row(itemAddress(entry), ConductorJson.encodeToJsonElement(Item.serializer(), data))
        }
        val metadata = plan.copy(items = emptyList(), documentText = null)
        val index = Index(document.copy(metadata = metadata, entries = emptyMap()), items)
        val pointer = row(indexAddress(scope), ConductorJson.encodeToJsonElement(Index.serializer(), index))
        val text = plan.documentText?.let { row(textAddress(scope), JsonPrimitive(it)) }
        val head = Head(pointer, plan.revision, text)
        val value = Subject(
            Kind.STATE, plan.title, PlanVocabulary, "Intent",
            ConductorJson.encodeToJsonElement(Head.serializer(), head), scope, address = "plan-document:${plan.thread}",
        )
        if (before[id] != value) changes[id] = value
        return changes
    }

    /** The caller just validated the document. Only the renewable deadlines need to be re-encoded. */
    fun renew(id: WorkId, document: PlanDocument, items: List<PlanItem>): Map<WorkId, Subject> {
        if ("metadata" in ((before[id] as Subject).extent as JsonObject)) {
            return write(id, document.copy(metadata = document.metadata.copy(items = items)))
        }
        items.forEachIndexed { index, item ->
            val previous = document.metadata.items[index]
            if (previous == item) return@forEachIndexed
            val entry = document.entries.getValue(item.id)
            val end = checkNotNull(item.lease).expiresAt
            check(previous.copy(lease = checkNotNull(previous.lease).copy(expiresAt = end)) == item)
            row(expiryAddress(entry), JsonPrimitive(end))
        }
        return changes
    }

    companion object {
        private fun indexAddress(scope: WorkId) = "plan-index:${scope.slot}"
        private fun textAddress(scope: WorkId) = "plan-text:${scope.slot}"
        private fun itemAddress(entry: PlanEntry) = "plan-item:${entry.subject.slot}"
        private fun expiryAddress(entry: PlanEntry) = "plan-expiry:${entry.subject.slot}"

        private fun Subject.belongs(scope: WorkId) = this.scope == scope && vocabulary == PlanVocabulary

        private fun Snapshot.facet(id: WorkId, scope: WorkId, address: String): JsonElement {
            val row = checkNotNull(get(id) as? Subject) { "Missing plan facet $id" }
            check(row.belongs(scope) && row.address == address) { "Misbound plan facet $id" }
            return checkNotNull(row.extent)
        }

        private fun Snapshot.item(id: WorkId, scope: WorkId, watched: MutableList<WorkId>? = null): Item {
            watched?.add(id)
            val row = checkNotNull(get(id) as? Subject) { "Missing plan item $id" }
            val item = ConductorJson.decodeFromJsonElement(Item.serializer(), checkNotNull(row.extent))
            check(row.belongs(scope) && row.address == itemAddress(item.entry))
            watched?.add(item.entry.subject)
            check((get(item.entry.subject) as? Subject)?.scope == scope)
            check(item.metadata.lease == null)
            val holder = item.holder ?: return item
            watched?.add(holder.expiry)
            val expires = facet(holder.expiry, scope, expiryAddress(item.entry)).jsonPrimitive.long
            val lease = PlanLease(holder.by, holder.takenAt, expires)
            return item.copy(metadata = item.metadata.copy(lease = lease))
        }

        /** Inline documents are expanded on their next write. Historical frames retain their original seals. */
        fun read(at: Snapshot, row: Subject): PlanDocument = readInternal(at, row, watched = null)

        internal fun readWithWatched(at: Snapshot, row: Subject): Pair<PlanDocument, List<WorkId>> {
            val watched = ArrayList<WorkId>()
            val doc = readInternal(at, row, watched)
            return doc to watched
        }

        private fun readInternal(at: Snapshot, row: Subject, watched: MutableList<WorkId>?): PlanDocument {
            val data = row.extent as JsonObject
            if ("metadata" in data) return ConductorJson.decodeFromJsonElement(PlanDocument.serializer(), data)
            val scope = row.scope
            val head = ConductorJson.decodeFromJsonElement(Head.serializer(), data)
            watched?.add(head.index)
            val index = at.facet(head.index, scope, indexAddress(scope))
            val (document, rows) = ConductorJson.decodeFromJsonElement(Index.serializer(), index)
            val plan = document.metadata
            check(row.address == "plan-document:${plan.thread}" && plan.revision == head.revision)
            val text = head.text?.let {
                watched?.add(it)
                at.facet(it, scope, textAddress(scope)).jsonPrimitive.content
            }
            val items = rows.map { at.item(it, scope, watched) }
            val entries = items.associate { it.metadata.id to it.entry }
            check(entries.size == rows.size) { "Duplicate plan item" }
            return document.copy(
                metadata = plan.copy(items = items.map { it.metadata }, documentText = text),
                entries = entries,
            )
        }
    }
}
