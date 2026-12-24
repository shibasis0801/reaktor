package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.RuntimeKind
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RunHandleTest {
    private val ownerId = "a".repeat(64)

    @Test
    fun qualifiedRunRefParsesValidValuesAndRejectsMalformedOrTraversalInputs() {
        val ref = QualifiedRunRef(ownerId, "run-42_alpha.1")
        assertEquals("owner:$ownerId/run:run-42_alpha.1", ref.qualifiedId)
        assertEquals(ref, QualifiedRunRef.parse(ref.qualifiedId))

        assertNull(QualifiedRunRef.parse("run-42"))
        assertNull(QualifiedRunRef.parse("owner:/run:run-42"))
        assertNull(QualifiedRunRef.parse("owner:$ownerId/run:"))
        assertNull(QualifiedRunRef.parse("owner:../run:run-42"))
        assertNull(QualifiedRunRef.parse("owner:$ownerId/run:.."))
        assertNull(QualifiedRunRef.parse("owner:$ownerId/run:a/b"))
        assertFailsWith<IllegalArgumentException> { QualifiedRunRef("..", "run-1") }
        assertFailsWith<IllegalArgumentException> { QualifiedRunRef(ownerId, ".") }
    }

    @Test
    fun runHandleEnforcesStateInvariantsMonotonicRevisionsAndJsonRoundTrip() {
        val initial = RunHandle(
            ownerId = ownerId,
            ownerRoot = "/work/project",
            runId = "run-1",
            provider = RuntimeKind.Codex,
            threadId = "thread-1",
            revision = 2L,
        )
        assertEquals(NativeAddressState.Pending, initial.nativeAddressState)
        assertNull(initial.nativeAddress)

        val published = initial.withNativeAddress("codex:thread-99", nextRevision = 3L)
        assertEquals(NativeAddressState.Published, published.nativeAddressState)
        assertEquals("codex:thread-99", published.nativeAddress)
        assertEquals(3L, published.revision)

        val encoded = Json.encodeToString(RunHandle.serializer(), published)
        assertEquals(published, Json.decodeFromString(RunHandle.serializer(), encoded))

        val unavailable = initial.markUnavailable(nextRevision = 4L)
        assertEquals(NativeAddressState.Unavailable, unavailable.nativeAddressState)
        assertNull(unavailable.nativeAddress)

        assertFailsWith<IllegalArgumentException> { published.withNativeAddress("codex:t", nextRevision = 1L) }
        assertFailsWith<IllegalArgumentException> {
            RunHandle(ownerId, "/work/../escape", "run-1", RuntimeKind.Codex)
        }
        assertFailsWith<IllegalArgumentException> {
            RunHandle(
                ownerId,
                "/work/project",
                "run-1",
                RuntimeKind.Codex,
                nativeAddress = "codex:t",
                nativeAddressState = NativeAddressState.Pending,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            RunHandle(
                ownerId,
                "/work/project",
                "run-1",
                RuntimeKind.Codex,
                nativeAddress = null,
                nativeAddressState = NativeAddressState.Published,
            )
        }
    }

    @Test
    fun harnessLaneAttachesHandleAndPublishesNativeAddress() {
        val lane = HarnessLane(
            laneId = "lane-1",
            provider = HarnessProvider.Codex,
            workspaceRoot = "/work/project",
            modelTier = "max",
        )
        val initial = RunHandle(ownerId, "/work/project", "run-1", RuntimeKind.Codex, revision = 1L)
        val attached = lane.attachHandle(initial)
        assertEquals(initial, attached.runHandle)

        val updated = attached.publishNativeAddress("codex:abc-123", revision = 2L)
        assertEquals(NativeAddressState.Published, updated.runHandle?.nativeAddressState)
        assertEquals("codex:abc-123", updated.runHandle?.nativeAddress)
        assertEquals(2L, updated.runHandle?.revision)
    }
}
