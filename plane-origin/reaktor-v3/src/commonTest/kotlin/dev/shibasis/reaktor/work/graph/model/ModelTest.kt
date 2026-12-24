package dev.shibasis.reaktor.work.graph.model

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Aspect
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Budget
import dev.shibasis.reaktor.work.graph.Column
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Construction
import dev.shibasis.reaktor.work.graph.Contributes
import dev.shibasis.reaktor.work.graph.Curriculum
import dev.shibasis.reaktor.work.graph.Decides
import dev.shibasis.reaktor.work.graph.Family
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Modality
import dev.shibasis.reaktor.work.graph.Predicate
import dev.shibasis.reaktor.work.graph.PredicateSet
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.Software
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.Structural
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.Uses
import dev.shibasis.reaktor.work.graph.Vocabulary
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.dependents
import dev.shibasis.reaktor.work.graph.ends
import dev.shibasis.reaktor.work.graph.family
import dev.shibasis.reaktor.work.graph.kind
import dev.shibasis.reaktor.work.graph.predicate
import dev.shibasis.reaktor.work.graph.roles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelTest {
    @Test
    fun theModelHasEightKindsSixteenFamiliesAndFourModalities() {
        assertEquals(8, Kind.entries.size)
        assertEquals(16, Family.entries.size)
        assertEquals(4, Modality.entries.size)
        assertEquals(listOf(Independence.SELF, Independence.RELATED, Independence.INDEPENDENT, Independence.MECHANICAL), Independence.entries)
    }

    @Test
    fun everyElementMapsToItsKindOrFamily() {
        val x = WorkId(9)
        val terms = Terms(x, x, x, lease = setOf(WorkId(10)))
        val nodes = listOf(
            Scope("site", null),
            Actor("agent", ActorRole.AGENT, x),
            Proposition("p", x, query = QueryExpr.Const(Truth.HOLDS)),
            Record("digest", x, 0, "content", x),
            Resource("crane", 1, x),
            Subject(Kind.OPERATOR, "parse", Software, "Program", null, x),
        )
        assertEquals(
            listOf(Kind.SCOPE, Kind.ACTOR, Kind.PROPOSITION, Kind.RECORD, Kind.RESOURCE, Kind.OPERATOR),
            nodes.map {
                it.kind
            }
        )
        val assertions = listOf(
            Commits(terms, x, x, x),
            Attests(x, x, x, Truth.HOLDS, emptySet(), 0, x),
            Decides(x, x, x, Stance.ADOPT, emptyList(), null, null, x),
            Grants(x, x, emptySet(), x, budgets = listOf(Budget(WorkId(11), 1), Budget(WorkId(12), 2))),
            Contributes(x, x, x),
            Uses(x, x, 1, 0, 1, x, x),
            Structural(Family.REFINES, listOf(x, x), x),
        )
        assertEquals(
            listOf(Family.COMMITS, Family.ATTESTS, Family.DECIDES, Family.GRANTS, Family.CONTRIBUTES, Family.USES, Family.REFINES),
            assertions.map { it.family },
        )
        assertEquals(WorkId(10), assertions.first().ends().last())
        assertions.forEach { element ->
            assertEquals(element.roles().size, element.roles().map { it.first }.toSet().size, "$element repeats a role")
        }
    }

    @Test
    fun vocabulariesStartAtIntent() {
        assertEquals(listOf(7, 5, 4, 2), listOf(Software, Construction, Curriculum, Files).map { it.levels.size })
        assertEquals(6, Software.rank("Machine"))
        assertFailsWith<IllegalArgumentException> { Vocabulary("bad", listOf("Design")) }
        assertFailsWith<IllegalArgumentException> { Construction.rank("Program") }
    }

    @Test
    fun columnsArePersistentAcrossChunks() {
        val empty = Column<String>()
        val one = empty.with(mapOf(3 to "three", 5_000 to "five thousand"))
        val two = one.with(mapOf(3 to null, 4 to "four"))
        assertNull(empty[3])
        assertEquals("three", one[3])
        assertEquals(listOf(3 to "three", 5_000 to "five thousand"), one.entries().toList())
        assertEquals(listOf(4 to "four", 5_000 to "five thousand"), two.entries().toList())
    }

    @Test
    fun predicateSetsHoldSparsePredicates() {
        val set = PredicateSet()
        listOf(1, 64, 65, 4_000).forEach { set.add(Predicate(it)) }
        assertTrue(Predicate(65) in set)
        assertFalse(Predicate(2) in set)
        assertFalse(Predicate(100_000) in set)
        assertEquals(listOf(1, 64, 65, 4_000), set.predicates().map { it.index }.toList())
    }

    @Test
    fun anElementAndItsDependentsAreSeparatePredicates() {
        val id = WorkId(21)
        assertEquals(id, id.predicate.id)
        assertEquals(id, id.dependents.id)
        assertEquals(Aspect.ELEMENT, id.predicate.aspect)
        assertEquals(Aspect.DEPENDENTS, id.dependents.aspect)
        assertNotEquals(id.predicate, id.dependents)
    }
}
