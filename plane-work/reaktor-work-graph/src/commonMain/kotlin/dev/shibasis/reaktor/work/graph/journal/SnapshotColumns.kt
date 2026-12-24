package dev.shibasis.reaktor.work.graph.journal

import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.work.graph.Cell
import dev.shibasis.reaktor.work.graph.CommitmentHistory
import dev.shibasis.reaktor.work.graph.DatabaseJournal
import dev.shibasis.reaktor.work.graph.Predicate
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.SnapshotImage
import dev.shibasis.reaktor.work.graph.Transition
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.Write
import dev.shibasis.reaktor.work.graph.hash.Hasher
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class CheckpointConflict(revision: Long) :
    IllegalStateException("Checkpoint head changed while writing revision $revision")

internal class SnapshotColumns(
    private val database: ObjectDatabase,
    private val namespace: String,
    private val legacy: String,
    // Transition-only consumers still reconstruct raw checkpoint columns directly.
    private val bodies: PublicationBodies? = null,
) {
    private val heads = "$namespace/snapshot-heads"
    private val current = "$namespace/snapshot-head"
    private val garbage = "$namespace/snapshot-retiring"

    // Only the last successful, immutable generation can supply clean page digests.
    private var cached: Map<String, Map<Long, Page>> = emptyMap()
    private var cachedRevision = -1L

    internal fun cachedPageDigests(): Map<String, Map<Long, String>> =
        cached.mapValues { (_, column) -> column.mapValues { (_, page) -> page.digest } }

    suspend fun previousRevision(): Long = pointer().value?.previous ?: 0

    suspend fun verifiedHead(revision: Long): Boolean = pointer().value?.let {
        it.revision == revision && it.digest != null
    } == true

    suspend fun revision(): Long = pointer().value?.revision ?: legacy()?.revision ?: 0L

    suspend fun latest(through: Long = Long.MAX_VALUE): SnapshotImage? {
        val pointer = pointer().value ?: return legacy()?.takeIf { it.revision <= through }
        val head = pointer.revision
        val requested = minOf(through, head)
        if (requested == head) {
            val row = database.get(heads, DatabaseJournal.key(head), Manifest::class, Manifest.serializer())
            val manifest = checkNotNull(row?.value) { "Missing snapshot head $head" }
            check(manifest.revision == head && manifest.digest == pointer.digest) { "Invalid snapshot pointer" }
            return unpack(manifest)
        }
        val manifest = database.getRange(
            heads, Manifest::class, Manifest.serializer(), from = DatabaseJournal.key(0),
            until = DatabaseJournal.key(requested + 1), descending = true, limit = 1
        ).singleOrNull()?.value
        return manifest?.let { unpack(it) } ?: legacy()?.takeIf { it.revision <= through }
    }

    suspend fun checkpoint(snapshot: Snapshot): Long {
        val previous = pointer()
        val priorRevision = previous.value?.revision ?: legacy()?.revision ?: 0
        if (snapshot.revision <= priorRevision) return priorRevision
        val pages = mutableMapOf<String, Map<Long, Page>>()
        val prior = previous.value?.let { pointer ->
            database.get(heads, DatabaseJournal.key(pointer.revision), Manifest::class, Manifest.serializer())?.value
        }
        val manifest = pack(snapshot, pages, prior)
        val key = DatabaseJournal.key(snapshot.revision)
        if (!database.insert(heads, key, manifest, Manifest.serializer())) {
            check(database.get(heads, key, Manifest::class, Manifest.serializer())?.value == manifest) {
                "Snapshot head $key has different content"
            }
        }
        val next = Pointer(snapshot.revision, priorRevision, manifest.digest)
        if (!database.write(current, CURRENT, previous.stamp, next, Pointer.serializer())) {
            throw CheckpointConflict(snapshot.revision)
        }
        cached = pages
        cachedRevision = snapshot.revision
        return snapshot.revision
    }

    /** Removes obsolete checkpoint manifests and chunks referenced only by those removed manifests. */
    suspend fun prune(keepLatest: Int = 2): Int {
        require(keepLatest >= 1) { "At least one checkpoint head must be retained" }
        val head = pointer().value?.revision ?: return 0
        deleteSupersededLegacy(head)
        val all = database.getAll(heads, Manifest::class, Manifest.serializer()).sortedBy { it.value.revision }
        val retained = retainedRevisions(all.map { it.value.revision }, head, keepLatest)
        val obsolete = all.filter { it.value.revision !in retained }
        for (row in obsolete) database.insert(garbage, row.key, row.value, Manifest.serializer())
        finishPruning()
        return obsolete.size
    }

    /** The durable manifest list is also the deletion worklist if a process dies during a sweep. */
    suspend fun finishPruning() {
        val pending = database.getAll(garbage, Manifest::class, Manifest.serializer())
        if (pending.isEmpty()) return
        val head = checkNotNull(pointer().value).revision
        check(pending.all { it.value.revision < head && it.key == DatabaseJournal.key(it.value.revision) })
        val keys = pending.map { it.key }
        database.deleteAll(heads, keys)
        val surviving = database.getAll(heads, Manifest::class, Manifest.serializer()).map { it.value }
        pruneObsoleteChunks(pending.map { it.value }, surviving)
        database.deleteAll(garbage, keys)
    }

    private fun retainedRevisions(revisions: List<Long>, head: Long, keepLatest: Int): Set<Long> =
        (revisions.filter { it <= head }.takeLast(keepLatest) + revisions.filter { it > head }).toSet()

    private suspend fun deleteSupersededLegacy(head: Long) {
        val stale = legacy() ?: return
        if (stale.revision <= head) database.delete(legacy, "latest")
    }

    private suspend fun pruneObsoleteChunks(obsolete: List<Manifest>, surviving: List<Manifest>) {
        val liveByColumn = HashMap<String, MutableSet<String>>()
        for (manifest in surviving) {
            for ((name, column) in manifest.columns) {
                liveByColumn.getOrPut(name) { HashSet() }.addAll(column.chunks)
            }
        }
        val deadByColumn = HashMap<String, MutableSet<String>>()
        for (manifest in obsolete) {
            for ((name, column) in manifest.columns) {
                val live = liveByColumn[name].orEmpty()
                val dead = column.chunks.filter { it !in live }
                if (dead.isNotEmpty()) deadByColumn.getOrPut(name) { LinkedHashSet() }.addAll(dead)
            }
        }
        for ((name, dead) in deadByColumn) {
            database.deleteAll(chunks(name), dead)
        }
    }

    private suspend fun pack(
        snapshot: Snapshot, pages: MutableMap<String, Map<Long, Page>>, prior: Manifest?,
    ): Manifest {
        val image = snapshot.image()
        val columns = LinkedHashMap<String, Column>()
        val previous = prior?.columns?.mapValues { (_, column) -> column.chunks.associateBy { it.substringAfter(':') } }
        suspend fun chunk(name: String, piece: JsonElement): String =
            writeChunk(name, piece, image.revision, previous?.get(name).orEmpty())
        suspend fun scalar(name: String, value: JsonPrimitive) {
            columns[name] = Column(false, listOf(chunk(name, value)))
        }
        suspend fun <T> rows(name: String, values: List<T>, serializer: KSerializer<T>, index: (T) -> Long) {
            val cleanPages = cached[name]?.takeIf { cachedRevision == prior?.revision }
            val buckets = values.groupBy { index(it) / CHUNK_ROWS }
            val listSerializer = ListSerializer(serializer)
            val generation = LinkedHashMap<Long, Page>(buckets.size)
            for ((id, bucket) in buckets) {
                val encoded = WorkGraphJson.encodeToString(listSerializer, bucket)
                val fingerprint = Hasher.SHA256.digest(encoded.encodeToByteArray())
                val clean = cleanPages?.get(id)?.takeIf { it.fingerprint == fingerprint }
                generation[id] = clean ?: Page(
                    fingerprint = fingerprint,
                    digest = if (name == "elements" && bodies != null) {
                        chunk(name, WorkGraphJson.encodeToJsonElement(listSerializer, bucket))
                    } else {
                        writeEncodedChunk(name, encoded, fingerprint, image.revision, previous?.get(name).orEmpty())
                    },
                )
            }
            pages[name] = generation
            columns[name] = Column(true, generation.values.map { it.digest })
        }
        suspend fun <T> cells(name: String, values: List<Cell<T>>?, serializer: KSerializer<T>) {
            if (values != null) rows(name, values, Cell.serializer(serializer)) { it.index.toLong() }
        }
        val ids = ListSerializer(WorkId.serializer())
        scalar("revision", JsonPrimitive(image.revision))
        scalar("sequence", JsonPrimitive(image.sequence))
        image.highWater?.let { scalar("highWater", JsonPrimitive(it)) }
        image.journalDigest?.let { scalar("journalDigest", JsonPrimitive(it)) }
        rows("elements", image.elements, Write.serializer()) { it.id.slot.toLong() }
        rows("history", image.history, Transition.serializer()) { it.revision }
        cells("created", image.created, Long.serializer())
        cells("written", image.written, Long.serializer())
        cells("leases", image.leases, WorkId.serializer())
        cells("guards", image.guards, ids)
        cells("observed", image.observed, ListSerializer(Predicate.serializer()))
        cells("holds", image.holds, ids)
        cells("delegations", image.delegations, ids)
        cells("incidence", image.incidence, ids)
        cells("keys", image.keys, Long.serializer())
        cells("activity", image.activity, Long.serializer())
        cells("revoked", image.revoked, Long.serializer())
        cells("progress", image.progress, CommitmentHistory.serializer())
        cells("creators", image.creators, WorkId.serializer())
        val manifest = Manifest(image.revision, columns)
        return manifest.copy(digest = manifest.checksum())
    }

    private suspend fun unpack(manifest: Manifest): SnapshotImage {
        check(manifest.digest == null || manifest.digest == manifest.checksum()) { "Corrupt snapshot manifest" }
        val fields = LinkedHashMap<String, JsonElement>()
        for ((name, column) in manifest.columns) {
            val pieces = column.chunks.map { readChunk(name, it) }
            fields[name] = if (column.array) JsonArray(pieces.flatMap { it as JsonArray }) else pieces.single()
        }
        val image = WorkGraphJson.decodeFromJsonElement(SnapshotImage.serializer(), JsonObject(fields))
        check(image.revision == manifest.revision) { "Snapshot contents have the wrong revision" }
        return image
    }

    private suspend fun writeChunk(name: String, piece: JsonElement, revision: Long, prior: Map<String, String>): String {
        val encoded = (if (name == "elements" && bodies != null) bodies.detach(piece) else piece).toString()
        val digest = Hasher.SHA256.digest(encoded.encodeToByteArray())
        return writeEncodedChunk(name, encoded, digest, revision, prior)
    }

    private suspend fun writeEncodedChunk(
        name: String,
        encoded: String,
        digest: String,
        revision: Long,
        prior: Map<String, String>,
    ): String {
        // Reuse only from the pinned predecessor. Reintroduced data gets a new key so a stale sweep
        // cannot remove a chunk that was dropped and later recreated with identical content.
        val inherited = prior[digest]
        val key = inherited ?: "$revision:$digest"
        if (inherited != null || !database.insert(chunks(name), key, encoded, String.serializer())) {
            check(database.get(chunks(name), key, String::class, String.serializer())?.value == encoded) {
                "Conflicting snapshot chunk $name/$key"
            }
        }
        return key
    }

    private suspend fun readChunk(name: String, digest: String): JsonElement {
        val encoded = checkNotNull(database.get(chunks(name), digest, String::class, String.serializer())?.value) {
            "Missing snapshot chunk $name/$digest"
        }
        check(Hasher.SHA256.digest(encoded.encodeToByteArray()) == digest.substringAfter(':')) {
            "Snapshot chunk $name/$digest is corrupt"
        }
        val piece = WorkGraphJson.parseToJsonElement(encoded)
        return if (name == "elements" && bodies != null) bodies.restore(piece) else piece
    }

    private suspend fun pointer() = database.stamped(current, CURRENT, Pointer::class, Pointer.serializer())

    private suspend fun legacy() =
        database.get(legacy, "latest", SnapshotImage::class, SnapshotImage.serializer())?.value

    private fun chunks(column: String) = "$namespace/snapshot-chunks/$column"
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.journal.Pointer")
private data class Pointer(val revision: Long, val previous: Long = 0, val digest: String? = null)

private data class Page(val fingerprint: String, val digest: String)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.journal.Manifest")
private data class Manifest(val revision: Long, val columns: Map<String, Column>, val digest: String? = null) {
    fun checksum(): String {
        val ordered = columns.entries.sortedBy { it.key }.associate { it.toPair() }
        val encoded = WorkGraphJson.encodeToString(serializer(), Manifest(revision, ordered))
        return Hasher.SHA256.digest(encoded.encodeToByteArray())
    }
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.journal.Column")
private data class Column(val array: Boolean, val chunks: List<String>)

private const val CHUNK_ROWS = 512
private const val CURRENT = "current"
