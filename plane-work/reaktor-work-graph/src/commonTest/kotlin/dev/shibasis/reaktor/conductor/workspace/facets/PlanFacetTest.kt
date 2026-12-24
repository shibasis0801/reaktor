@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.conductor.workspace.facets

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.PlanCompletionReport
import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.PlanDocument
import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.PlanOp
import dev.shibasis.reaktor.conductor.workspace.PlanPatch
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.board.readPlans
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLease
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLedger
import dev.shibasis.reaktor.conductor.workspace.plan.renewPlanLeases
import dev.shibasis.reaktor.conductor.workspace.plan.writePlan
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.EvidenceKind
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.hash.Hasher
import dev.shibasis.reaktor.work.graph.requireAdmitted
import dev.shibasis.reaktor.work.graph.standing
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlanFacetTest {
    private val thread = "codex:worker"
    private val worker = BoardActor(BoardActorKind.Agent, "Worker", session = thread, principal = thread)
    private val body = "Migration procedure\n".repeat(4000)
    private val plan = WorkPlan(
        thread, "Release", createdBy = worker, createdAt = 1, updatedAt = 1, documentText = body,
        items = listOf(
            PlanItem("stage", "Stage", status = PlanStatus.Doing, by = worker, lease = PlanLease(worker, 1, 200)),
            PlanItem("ship", "Publish", after = listOf("stage")),
        ),
    )
    private val artifacts = "work-graph/workspace/artifacts"
    private val frames = "work-graph/workspace/frames"

    @Test
    fun heartbeatWritesOnlyTheDeadlineAndKeepsHistoricalTextAndLease() = runTest {
        val db = MemoryObjectDatabase()
        val workspace = WorkspaceGraph.open(db, clock = { 1 })
        workspace.edit { PlanLedger.import(it, listOf(plan), 1) }
        val initial = workspace.snapshot()
        assertEquals(2, initial.subjectsIn("plan-item").count())
        val head = initial.subjectsIn("plan-document").single().second
        assertTrue(head.extent.toString().encodeToByteArray().size < 256)
        val previous = db.exportRaw(artifacts).associateBy { it.key }
        assertEquals(0, workspace.renewPlanLeases(worker, "codex:other", 100, 150))
        assertEquals(1, workspace.renewPlanLeases(worker, thread, 100, 150))
        assertEquals(previous, db.exportRaw(artifacts).associateBy { it.key })
        val row = db.exportRaw(frames).maxBy { it.key }
        val bytes = row.payload.encodeToByteArray().size
        assertTrue(bytes < 1500, "Lease publication used $bytes bytes")
        assertEquals(0, workspace.renewPlanLeases(worker, thread, 100 + PlanLease.DurationMillis, 150))
        workspace.checkpoint()
        val reopened = WorkspaceGraph.open(db)
        val recovered = assertNotNull(reopened.readPlans().plan(thread))
        assertEquals(body, recovered.documentText)
        assertEquals(100 + PlanLease.DurationMillis, recovered.item("stage")?.lease?.expiresAt)
        assertEquals(initial.digest(), assertNotNull(reopened.atRevision(initial.revision)).digest())
        assertEquals(workspace.snapshot().digest(), reopened.snapshot().digest())
    }

    @Test
    fun anInlineDocumentMigratesOnWriteAndAGapOrDigestMismatchCannotMasqueradeAsAnEmptyPlan() = runTest {
        val db = MemoryObjectDatabase()
        val workspace = WorkspaceGraph.open(db)
        workspace.edit { graph ->
            PlanLedger.import(graph, listOf(plan), 1)
            val (id, _, document) = assertNotNull(PlanData.document(graph.store.snapshot(), thread))
            val legacy = ConductorJson.encodeToJsonElement(PlanDocument.serializer(), document)
            graph.engine.write(id, 2) { (it as Subject).copy(extent = legacy) }.requireAdmitted()
        }
        val restored = WorkspaceGraph.open(db)
        assertEquals(plan, restored.readPlans().plan(thread))
        assertEquals(1, restored.renewPlanLeases(worker, thread, 100, 150))
        val head = restored.snapshot().subjectsIn("plan-document").single().second
        assertTrue(head.extent.toString().length < 256)
        restored.checkpoint()
        val digest = Hasher.SHA256.digest(JsonPrimitive(body).toString().encodeToByteArray())
        val original = assertNotNull(db.exportOne(artifacts, digest))
        db.delete(artifacts, digest)
        assertFailsWith<IllegalStateException> { WorkspaceGraph.open(db) }
        db.put(artifacts, digest, "wrong", String.serializer())
        assertFailsWith<IllegalStateException> { WorkspaceGraph.open(db) }
        db.importRaw(listOf(original))
        assertEquals(restored.snapshot().digest(), WorkspaceGraph.open(db).snapshot().digest())
    }

    @Test
    fun aCompletionMustKeepItsOwnDeliveryReceiptAndCannotProveIndependentVerification() = runTest {
        val db = MemoryObjectDatabase()
        val workspace = WorkspaceGraph.open(db)
        workspace.edit { PlanLedger.import(it, listOf(plan), 1) }
        val op = PlanOp.Status("stage", PlanStatus.Done, result = PlanCompletionReport("Staged"))
        val applied = workspace.writePlan(thread, PlanPatch(listOf(op)), worker, workspace.snapshot().revision, 10)
        assertEquals(emptyList(), applied.refused)
        val at = WorkspaceGraph.open(db).snapshot()
        val document = assertNotNull(PlanData.document(at, thread)).third
        val entry = document.entries.getValue("stage")
        val receipt = at[document.visibleEvidence.getValue("stage")] as Attests
        assertEquals(Store.ENGINE, receipt.verifier)
        assertEquals(EvidenceKind.RECEIPT, receipt.provenance?.policy?.kind)
        assertEquals(entry.subject, receipt.provenance?.policy?.subject)
        assertEquals(Truth.UNKNOWN, at.standing(entry.delivered, Independence.INDEPENDENT, 11))
        assertEquals("Staged", document.project(at).item("stage")?.completion?.summary)
        val wrong = document.copy(visibleEvidence = mapOf("stage" to document.entries.getValue("ship").subject))
        assertFailsWith<IllegalStateException> { wrong.project(at) }
        val author = receipt.about.single { at[it] is Record }
        val image = at.image()
        for (missing in listOf(author, receipt.evidence)) {
            val incomplete = Snapshot.of(image.copy(elements = image.elements.filterNot { it.id == missing }))
            assertFailsWith<IllegalStateException> { document.project(incomplete) }
        }
    }
}
