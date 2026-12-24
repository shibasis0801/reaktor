@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.hash

import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A terminal entry hash commits transitively to every predecessor. Binding the range also detects a cut frame. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.hash.FrameRoot")
data class FrameRoot(
    val publication: Long,
    val first: Long,
    val last: Long,
    val previous: String?,
    val head: String,
) {
    fun digest(): String =
        Hasher.SHA256.digest(WorkGraphJson.encodeToJsonElement(serializer(), this).canonical("frame"))
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.hash.JournalFrame")
data class JournalFrame(val entries: List<JournalEntry>, val root: FrameRoot) {
    fun replay(base: Snapshot, expectedRoot: String = root.digest()): Snapshot {
        val bound = binding(base, entries)
        val after = Store.replay(entries, base)
        if (root != bound || root.digest() != expectedRoot) {
            throw Divergence(minOf(root.last, after.sequence) + if (root.last == after.sequence) 0 else 1, "frame root")
        }
        return after
    }

    companion object {
        fun bind(base: Snapshot, entries: List<JournalEntry>): JournalFrame {
            val frame = JournalFrame(entries.toList(), binding(base, entries))
            frame.replay(base)
            return frame
        }

        private fun binding(base: Snapshot, entries: List<JournalEntry>): FrameRoot {
            val publication = base.revision + 1
            if (entries.isEmpty()) throw Divergence(base.sequence + 1, "empty frame")
            for ((index, row) in entries.withIndex()) {
                val sequence = base.sequence + index + 1
                val actual = row.transition.publication ?: row.revision
                if (row.revision != sequence || actual != publication || row.digest == null) {
                    throw Divergence(sequence, "unexpected frame member")
                }
            }
            return FrameRoot(
                publication, base.sequence + 1, entries.last().revision, base.journalDigest,
                requireNotNull(entries.last().digest),
            )
        }
    }
}
