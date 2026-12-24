@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.federation

import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.StagedJournal
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.hash.Divergence
import dev.shibasis.reaktor.work.graph.hash.checkpoint
import dev.shibasis.reaktor.work.graph.hash.ed25519Signer
import dev.shibasis.reaktor.work.graph.hash.ed25519Trust
import java.security.KeyPairGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class ForeignCommitmentTest {
    private val source = GraphId("north", "tasks")
    private val destination = GraphId("south", "tasks")
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val signer = ed25519Signer(keys.private)
    private val trust = ed25519Trust(mapOf("issuer" to keys.public, "other" to keys.public))
    private val base = Store.genesis()

    private inner class Ledger(count: Int = 5, name: String = "private actor") {
        val sink = StagedJournal(1)
        val project = Project(journal = sink)
        val worker = project.actor(name)
        val reader = project.graph.store.readView(worker.actor, worker.grant, project.scope)
        val goal = project.flag("private goal").second
        val ids = List(count) { index ->
            val terms = Terms(worker.actor, worker.actor, goal, category = "category-$index")
            worker.agree(terms, worker)
        }
        val frame = sink.frame(base)
        val publication = frame.federate(base, source, destination, "issuer", signer)

        fun proof(index: Int = 0) = publication.prove(ids[index], reader)
    }

    @Test
    fun identityUsesBothPersistentComponentsAndNoMutableState() {
        assertEquals("34d1badd202f60c765eab48a637739ef8678a2955c7fd416f625775af2475b68", source.stream)
        assertNotEquals(GraphId("a/b", "c").stream, GraphId("a", "b/c").stream)
        assertNotEquals(source.stream, destination.stream)
        assertFailsWith<IllegalArgumentException> { GraphId(" ", "tasks") }
        assertFailsWith<IllegalArgumentException> { GraphId("north", "") }
    }

    @Test
    fun signedProofRoundTripsWithoutDisclosingOtherRows() {
        val ledger = Ledger()
        ledger.ids.forEachIndexed { index, id ->
            val proof = ledger.proof(index)
            val wire = WorkGraphJson.encodeToString(CommitmentProof.serializer(), proof)
            assertFalse("private actor" in wire || "private goal" in wire || "elements" in wire)
            assertFalse("category-${(index + 1) % ledger.ids.size}" in wire)
            val decoded = WorkGraphJson.decodeFromString(CommitmentProof.serializer(), wire)
            val verified = decoded.verify(proof.reference, destination, "issuer", 1, trust)
            assertEquals(ledger.project.commitment(id), verified)
            assertNotSame(decoded.commitment, verified)
            assertEquals(ledger.project.snapshot.digest(), proof.checkpoint.binding.state)
            assertEquals(ledger.frame.root, proof.checkpoint.binding.frame)
        }
        assertEquals(1, ledger.proof(4).path.siblings.size)
        val singleton = Ledger(1).proof()
        assertTrue(singleton.path.siblings.isEmpty())
        assertEquals(State.ACTIVE, singleton.verify(singleton.reference, destination, "issuer", 1, trust).state)
    }

    @Test
    fun pinsSourceRecipientSlotKeyAndPublicationIndependentlyOfTheProof() {
        val ledger = Ledger()
        val proof = ledger.proof()
        val expected = proof.reference
        val relabeled = expected.copy(source = GraphId("east", "tasks"))
        val moved = expected.copy(id = ledger.ids[1])
        assertFailsWith<IllegalStateException> {
            proof.copy(reference = relabeled).verify(relabeled, destination, "issuer", 1, trust)
        }
        assertFailsWith<IllegalStateException> {
            proof.copy(reference = moved).verify(moved, destination, "issuer", 1, trust)
        }
        assertFailsWith<IllegalStateException> { proof.verify(expected, GraphId("east", "tasks"), "issuer", 1, trust) }
        assertFailsWith<IllegalStateException> { proof.verify(expected, destination, "other", 1, trust) }
        assertFailsWith<IllegalStateException> { proof.verify(expected, destination, "issuer", 2, trust) }
        assertFailsWith<IllegalStateException> {
            proof.verify(expected, destination, "issuer", 1, ed25519Trust(emptyMap()))
        }
        assertFailsWith<IllegalArgumentException> { ledger.frame.federate(base, source, source, "issuer", signer) }
    }

    @Test
    fun advancingThePublicationInvalidatesOldProofsEvenForUnchangedCommitments() {
        val ledger = Ledger(1)
        val first = ledger.proof()
        val previous = ledger.project.snapshot
        val sink = StagedJournal(2)
        val store = Store(initial = previous, journal = sink)
        WorkGraph(store).engine.add(Scope("next", ROOT), 2).admitted()
        val worker = ledger.worker
        val reader = store.readView(worker.actor, worker.grant, ledger.project.scope)
        val publication = sink.frame(previous).federate(previous, source, destination, "issuer", signer)
        val second = publication.prove(first.reference.id, reader)
        assertEquals(first.checkpoint.root, second.checkpoint.root)
        assertEquals(first.checkpoint.binding.frame.head, second.checkpoint.binding.frame.previous)
        assertNotEquals(first.reference, second.reference)
        assertEquals(first.commitment, second.verify(second.reference, destination, "issuer", 2, trust))
        assertFailsWith<IllegalStateException> { first.verify(first.reference, destination, "issuer", 2, trust) }
        assertFailsWith<IllegalStateException> { publication.prove(first.reference.id, ledger.reader) }
    }

    @Test
    fun differentSignedForkAtTheSamePublicationCannotReplaceAPinnedReference() {
        val first = Ledger().proof()
        val fork = Ledger(name = "another actor").proof()
        assertEquals(first.checkpoint.root, fork.checkpoint.root)
        assertNotEquals(first.checkpoint.binding.frame.head, fork.checkpoint.binding.frame.head)
        assertFailsWith<IllegalStateException> { fork.verify(first.reference, destination, "issuer", 1, trust) }
        assertFailsWith<IllegalStateException> {
            fork.copy(reference = first.reference).verify(first.reference, destination, "issuer", 1, trust)
        }
    }

    @Test
    fun rejectsAlteredRowsAndNoncanonicalPaths() {
        val ledger = Ledger()
        val proof = ledger.proof()
        val path = proof.path
        val siblings = path.siblings
        val invalid = listOf(
            proof.copy(commitment = proof.commitment.copy(state = State.DISCHARGED)),
            proof.copy(commitment = ledger.proof(1).commitment),
            proof.copy(path = path.copy(position = 1)),
            proof.copy(path = path.copy(position = -1)),
            proof.copy(path = path.copy(position = ledger.ids.size)),
            proof.copy(path = path.copy(siblings = siblings.reversed())),
            proof.copy(path = path.copy(siblings = siblings.dropLast(1))),
            proof.copy(path = path.copy(siblings = siblings + siblings.first())),
        )
        for (changed in invalid) {
            assertFailsWith<IllegalStateException> { changed.verify(proof.reference, destination, "issuer", 1, trust) }
        }
    }

    @Test
    fun recomputingTheReferenceDoesNotAuthenticateAnEditedCheckpoint() {
        val ledger = Ledger()
        val proof = ledger.proof()
        val header = proof.checkpoint
        val binding = header.binding
        val modified = listOf(
            header.copy(binding = binding.copy(state = "0".repeat(64))),
            header.copy(binding = binding.copy(frame = binding.frame.copy(publication = 2))),
            header.copy(destination = GraphId("west", "tasks")),
            header.copy(root = "0".repeat(64)),
            header.copy(size = header.size + 1),
        )
        for (checkpoint in modified) {
            val ref = proof.reference.copy(checkpoint = checkpoint.digest())
            val changed = proof.copy(reference = ref, checkpoint = checkpoint)
            assertFailsWith<IllegalStateException> { changed.verify(ref, checkpoint.destination, "issuer", 1, trust) }
        }
        val ordinary = ledger.frame.checkpoint(base, source.stream, "issuer", signer)
        for (signature in listOf(ordinary.signature, "", "AQ==", proof.signature + " ")) {
            val changed = proof.copy(signature = signature)
            assertFailsWith<IllegalStateException> { changed.verify(proof.reference, destination, "issuer", 1, trust) }
        }
    }

    @Test
    fun publicationRequiresVerifiedReplayAndCurrentScopedReadAccess() {
        val ledger = Ledger()
        val cut = ledger.frame.copy(entries = ledger.frame.entries.dropLast(1))
        assertFailsWith<Divergence> { cut.federate(base, source, destination, "issuer", signer) }
        val worker = ledger.worker
        val outside = ledger.project.graph.store.readView(worker.actor, worker.grant, ROOT)
        assertFailsWith<IllegalStateException> { ledger.publication.prove(ledger.ids.first(), outside) }
        assertFailsWith<IllegalStateException> { ledger.publication.prove(ledger.goal, ledger.reader) }
        ledger.proof()
        ledger.project.element("later", 1)
        assertFailsWith<IllegalStateException> { ledger.proof() }
        ledger.project.engine.revoke(worker.grant, 3).admitted()
        val updated = ledger.sink.frame(base).federate(base, source, destination, "issuer", signer)
        assertFailsWith<IllegalStateException> { updated.prove(ledger.ids.first(), ledger.reader) }
    }
}
