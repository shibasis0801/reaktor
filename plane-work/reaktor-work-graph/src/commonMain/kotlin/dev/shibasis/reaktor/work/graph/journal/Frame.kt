@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.reaktor.work.graph.journal

import dev.shibasis.reaktor.io.archive.Deflate
import dev.shibasis.reaktor.io.archive.Inflate
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.hash.Hasher
import dev.shibasis.reaktor.work.graph.hash.verify
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlin.io.encoding.Base64

/** The entries-only wire shape is shared by live rows and first-generation archives. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.journal.Frame")
internal data class Frame(
    val entries: List<JournalEntry>,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val archivedThrough: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val compressed: PackedEntries? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val artifact: PublicationRef? = null,
) {
    val through: Long
        get() = archivedThrough ?: artifact?.through ?: entries.last().transition.let { it.publication ?: it.revision }

    fun pack(): Frame {
        if (artifact != null) return this
        val bytes = WorkGraphJson.encodeToString(Entries, entries).encodeToByteArray()
        check(bytes.size <= Inflate.DEFAULT_MAX_SIZE) { "Publication exceeds the archive expansion bound" }
        val packed = PackedEntries(bytes.size, Hasher.SHA256.digest(bytes), Base64.encode(Deflate.deflate(bytes)))
        return Frame(emptyList(), compressed = packed)
    }

    fun verified(key: String): Frame {
        check(archivedThrough == null && artifact == null)
        val rows = compressed?.let {
            check(entries.isEmpty() && it.size in 1..Inflate.DEFAULT_MAX_SIZE)
            val bytes = Inflate.inflate(Base64.decode(it.deflate), expectedSize = it.size, maxSize = it.size)
            check(bytes.size == it.size && Hasher.SHA256.digest(bytes) == it.digest) { "Corrupt archive at $key" }
            WorkGraphJson.decodeFromString(Entries, bytes.decodeToString(throwOnInvalidSequence = true))
        } ?: entries
        check(rows.isNotEmpty() && (rows.first().transition.publication ?: rows.first().revision) == key.toLong())
        var previous = rows.first().previous
        for ((offset, row) in rows.withIndex()) {
            val legacyUnsigned = row.format == 0 && row.digest == null && previous == null
            check((row.digest != null || legacyUnsigned) && row.revision == rows.first().revision + offset &&
                row.transition.publication == rows.first().transition.publication)
            row.verify(previous)
            previous = row.digest
        }
        return Frame(rows)
    }
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.journal.PackedEntries")
internal data class PackedEntries(val size: Int, val digest: String, val deflate: String)

private val Entries = ListSerializer(JournalEntry.serializer())
