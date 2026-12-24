@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.hash

import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.StagedJournal
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.digest
import java.security.KeyPairGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SignatureTest {
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val trust = ed25519Trust(mapOf("issuer" to keys.public))
    private val base = Store.genesis()
    private val sink = StagedJournal(1)
    private val project = Project(journal = sink).also { it.actor("agent") }
    private val frame = sink.frame(base)

    @Test
    fun aTrustedCheckpointBindsStreamFrameHeadImageAndRevisionFloor() {
        val signed = frame.checkpoint(base, "ledger", "issuer", ed25519Signer(keys.private))
        val wire = WorkGraphJson.encodeToString(SignedCheckpoint.serializer(), signed)
        val decoded = WorkGraphJson.decodeFromString(SignedCheckpoint.serializer(), wire)
        assertEquals(project.snapshot.digest(), decoded.restore("ledger", trust, 1).digest())
        assertFailsWith<IllegalStateException> { decoded.restore("other", trust) }
        assertFailsWith<IllegalStateException> { decoded.restore("ledger", trust, 2) }
        assertFailsWith<IllegalStateException> { decoded.restore("ledger", ed25519Trust(emptyMap())) }
        val edited = decoded.copy(image = decoded.image.copy(highWater = 100))
        assertFailsWith<IllegalStateException> { edited.restore("ledger", trust) }
        val altered = decoded.copy(binding = decoded.binding.copy(frame = frame.root.copy(first = 0)))
        assertFailsWith<IllegalStateException> { altered.restore("ledger", trust) }
        assertFailsWith<IllegalStateException> { decoded.copy(signature = "AQ==").restore("ledger", trust) }
    }

    @Test
    fun aFrameCannotBeCutReorderedRelabelledOrReparented() {
        val rows = frame.entries
        assertEquals(project.snapshot.digest(), frame.replay(base, frame.root.digest()).digest())
        assertFailsWith<Divergence> { frame.copy(entries = rows.dropLast(1)).replay(base) }
        assertFailsWith<Divergence> { frame.copy(entries = rows.reversed()).replay(base) }
        val bad = rows.last().copy(transition = rows.last().transition.copy(publication = 2))
        assertFailsWith<Divergence> { frame.copy(entries = rows.dropLast(1) + bad).replay(base) }
        assertFailsWith<Divergence> { frame.replay(base, "wrong root") }
        assertFailsWith<Divergence> { frame.replay(project.snapshot) }
    }
}
