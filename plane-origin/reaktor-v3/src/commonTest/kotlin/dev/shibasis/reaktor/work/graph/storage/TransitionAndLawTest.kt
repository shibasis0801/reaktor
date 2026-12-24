package dev.shibasis.reaktor.work.graph.storage

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Family
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.JournalEntry
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Law
import dev.shibasis.reaktor.work.graph.MemoryJournal
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.TransitionEdge
import dev.shibasis.reaktor.work.graph.Witness
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.family
import dev.shibasis.reaktor.work.graph.roles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TransitionAndLawTest {
    private fun setupWorkspace(store: Store): Triple<WorkId, WorkId, WorkId> {
        val scope = store.allocate()
        val setup = store.submit(
            Submission(
                actor = Store.ENGINE,
                grant = Store.ENGINE_GRANT,
                now = 0L,
                change = { Patch("setup", mapOf(scope to Scope("workspace", ROOT))) },
            ),
        )
        assertIs<Outcome.Admitted>(setup)
        return Triple(scope, Store.ENGINE, Store.ENGINE_GRANT)
    }

    @Test
    fun transitionEdgePreservesRolesFamilyAndJournalRoundTrip() {
        val journal = MemoryJournal()
        val store = Store(journal = journal)
        val (scope, actor, grant) = setupWorkspace(store)

        val machineScope = store.allocate()
        val closedState = store.allocate()
        val openState = store.allocate()
        val trigger = store.allocate()
        val edgeId = store.allocate()

        val outcome = store.submit(
            Submission(
                actor = actor,
                grant = grant,
                now = 1L,
                change = {
                    Patch(
                        verb = "define-machine",
                        writes = mapOf(
                            machineScope to Scope("door", scope),
                            closedState to Scope("Closed", machineScope),
                            openState to Scope("Open", machineScope),
                            trigger to Subject(Kind.TYPE, "open", Files, "Subject", null, machineScope),
                            edgeId to TransitionEdge(
                                pre = listOf(closedState),
                                post = listOf(openState),
                                trigger = trigger,
                                scope = machineScope,
                            ),
                        ),
                    )
                },
            ),
        )
        assertIs<Outcome.Admitted>(outcome)

        val stored = store.snapshot()[edgeId] as TransitionEdge
        assertEquals(Family.TRANSITION, stored.family)
        assertEquals(
            listOf("pre 0" to closedState, "post 0" to openState, "trigger" to trigger),
            stored.roles(),
        )

        val encoded = WorkGraphJson.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(JournalEntry.serializer()),
            journal.entries(),
        )
        val decoded = WorkGraphJson.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(JournalEntry.serializer()),
            encoded,
        )
        val replayed = Store.replay(decoded)
        assertEquals(stored, replayed[edgeId])
        assertEquals(store.snapshot().digest(), replayed.digest())
    }

    @Test
    fun transitionEdgeRequiresNonEmptyPreAndPost() {
        assertFailsWith<IllegalArgumentException> {
            TransitionEdge(pre = emptyList(), post = listOf(ROOT), trigger = null, scope = ROOT)
        }
        assertFailsWith<IllegalArgumentException> {
            TransitionEdge(pre = listOf(ROOT), post = emptyList(), trigger = null, scope = ROOT)
        }
    }

    @Test
    fun storeLawRefusesIllegalTransitionAndJoinsReadSetForFreshness() {
        val guardFlag = WorkId(100)
        val law = Law { patch, before, after ->
            val watched = before.read(guardFlag) as? Subject
            if (watched?.name == "locked") {
                return@Law Witness(Clause.VALIDITY, guardFlag, reason = "guard is locked")
            }
            for (id in patch.writes.keys) {
                val previous = before.read(id) as? Subject ?: continue
                val updated = after.read(id) as? Subject ?: continue
                if (previous.name == "Closed" && updated.name == "Broken") {
                    return@Law Witness(Clause.VALIDITY, id, reason = "Closed cannot move directly to Broken")
                }
            }
            null
        }

        val store = Store(laws = listOf(law))
        val (scope, actor, grant) = setupWorkspace(store)
        val target = store.allocate()

        assertIs<Outcome.Admitted>(
            store.submit(
                Submission(
                    actor = actor,
                    grant = grant,
                    now = 1L,
                    change = {
                        Patch(
                            verb = "init",
                            writes = mapOf(
                                guardFlag to Subject(Kind.STATE, "unlocked", Files, "Subject", null, scope),
                                target to Subject(Kind.STATE, "Closed", Files, "Subject", null, scope),
                            ),
                        )
                    },
                ),
            ),
        )

        val refused = store.submit(
            Submission(
                actor = actor,
                grant = grant,
                now = 2L,
                change = { view ->
                    val current = view.get<Subject>(target)
                    Patch("break", mapOf(target to current.copy(name = "Broken")))
                },
            ),
        )
        val witness = assertIs<Outcome.Refused>(refused).witness
        assertEquals(Clause.VALIDITY, witness.clause)
        assertEquals(target, witness.predicate)
        assertTrue(witness.reason.contains("Closed cannot move directly to Broken"))

        val staleBase = store.snapshot()
        assertIs<Outcome.Admitted>(
            store.submit(
                Submission(
                    actor = actor,
                    grant = grant,
                    now = 3L,
                    change = { view ->
                        val flag = view.get<Subject>(guardFlag)
                        Patch("lock", mapOf(guardFlag to flag.copy(name = "locked")))
                    },
                ),
            ),
        )

        val staleAttempt = store.submit(
            Submission(
                actor = actor,
                grant = grant,
                now = 4L,
                change = { view ->
                    val current = view.get<Subject>(target)
                    Patch("open", mapOf(target to current.copy(name = "Open")))
                },
                base = staleBase,
            ),
        )
        val staleWitness = assertIs<Outcome.Refused>(staleAttempt).witness
        assertEquals(Clause.FRESHNESS, staleWitness.clause)
        assertEquals(guardFlag, staleWitness.predicate)
    }

    @Test
    fun authorityRefusesCyclicScopesCreatedWithinSamePatch() {
        val store = Store()
        val scopeA = store.allocate()
        val scopeB = store.allocate()
        val outcome = store.submit(
            Submission(
                actor = Store.ENGINE,
                grant = Store.ENGINE_GRANT,
                now = 1L,
                change = {
                    Patch(
                        verb = "cyclic-scopes",
                        writes = mapOf(
                            scopeA to Scope("a", scopeB),
                            scopeB to Scope("b", scopeA),
                        ),
                    )
                },
            ),
        )
        val witness = assertIs<Outcome.Refused>(outcome).witness
        assertEquals(Clause.AUTHORITY, witness.clause)
    }
}
