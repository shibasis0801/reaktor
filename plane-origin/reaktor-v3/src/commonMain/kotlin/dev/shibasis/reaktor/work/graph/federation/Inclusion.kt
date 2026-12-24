package dev.shibasis.reaktor.work.graph.federation

import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.Write
import dev.shibasis.reaktor.work.graph.hash.Hasher
import dev.shibasis.reaktor.work.graph.hash.canonical
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

private fun leaf(id: WorkId, value: Commits): String {
    val row = WorkGraphJson.encodeToJsonElement(Write.serializer(), Write(id, value))
    return Hasher.SHA256.digest(row.canonical("commitment-leaf"))
}

private fun branch(left: String, right: String): String {
    val children = JsonArray(listOf(JsonPrimitive(left), JsonPrimitive(right)))
    return Hasher.SHA256.digest(children.canonical("commitment-branch"))
}

/** Position and signed tree size determine every turn. An unpaired last node advances without a sibling. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.federation.InclusionPath")
data class InclusionPath(val position: Int, val siblings: List<String>) {
    internal fun verify(id: WorkId, value: Commits, checkpoint: CommitmentCheckpoint) {
        var width = checkpoint.size
        var index = position
        check(index in 0 until width) { "Invalid commitment position" }
        var hash = leaf(id, value)
        val path = siblings.iterator()
        while (width > 1) {
            if ((index xor 1) < width) {
                check(path.hasNext()) { "Incomplete inclusion path" }
                val sibling = path.next()
                check(sibling.length == 64) { "Malformed sibling digest" }
                hash = if (index % 2 == 0) branch(hash, sibling) else branch(sibling, hash)
            }
            index /= 2
            width = width / 2 + width % 2
        }
        check(!path.hasNext() && hash == checkpoint.root) { "Commitment inclusion mismatch" }
    }
}

/** Build once per publication. Keep only hashes and slot positions, never other commitments' contents. */
internal class CommitmentTree(snapshot: Snapshot) {
    private val positions = mutableMapOf<WorkId, Int>()
    private val levels = buildList<List<String>> {
        var level = snapshot.all<Commits>().mapIndexed { index, (id, value) ->
            positions[id] = index
            leaf(id, value)
        }.toList()
        require(level.isNotEmpty()) { "No commitments to export" }
        add(level)
        while (level.size > 1) {
            level = level.chunked(2) { if (it.size == 1) it.first() else branch(it.first(), it.last()) }
            add(level)
        }
    }

    val size: Int get() = positions.size
    val root: String get() = levels.last().single()

    fun path(id: WorkId, value: Commits): InclusionPath {
        val position = checkNotNull(positions[id]) { "Missing commitment" }
        check(levels.first()[position] == leaf(id, value)) { "Commitment differs from publication" }
        var index = position
        val siblings = levels.mapNotNull { level ->
            val sibling = level.getOrNull(index xor 1)
            index /= 2
            sibling
        }
        return InclusionPath(position, siblings)
    }
}
