package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.federation.ForeignCommitment
import dev.shibasis.reaktor.work.graph.hash.CheckpointBinding
import dev.shibasis.reaktor.work.graph.hash.FrameRoot
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class SerialNamePinTest {
    @Test
    fun persistedGraphTypesPinCanonicalWireNames() {
        assertEquals("dev.shibasis.reaktor.work.graph.WorkId", WorkId.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.work.graph.Write", Write.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.work.graph.JournalEntry", JournalEntry.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.work.graph.SnapshotImage", SnapshotImage.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.work.graph.Transition", Transition.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.work.graph.Terms", Terms.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.work.graph.Escalation", Escalation.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.work.graph.federation.ForeignCommitment", ForeignCommitment.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.work.graph.hash.CheckpointBinding", CheckpointBinding.serializer().descriptor.serialName)
        assertEquals("dev.shibasis.reaktor.work.graph.hash.FrameRoot", FrameRoot.serializer().descriptor.serialName)

        val encoded = Json.encodeToString(WorkId.serializer(), WorkId(1))
        assertEquals(WorkId(1), Json.decodeFromString(WorkId.serializer(), encoded))
    }
}
