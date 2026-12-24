package dev.shibasis.reaktor.work.graph.model

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.DeclarationExtent
import dev.shibasis.reaktor.work.graph.DeclarationSubjects
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Migration
import dev.shibasis.reaktor.work.graph.Modality
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Refusal
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.SubjectAddress
import dev.shibasis.reaktor.work.graph.SubjectSpaceAdapter
import dev.shibasis.reaktor.work.graph.SubjectSpaces
import dev.shibasis.reaktor.work.graph.Submission
import dev.shibasis.reaktor.work.graph.Temporal
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.agree
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.with
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SubjectSpaceTest {
    private class Disk(private val files: Map<String, String>) : SubjectSpaceAdapter {
        override val scheme = "file"
        override val vocabulary = Files

        override fun level(address: SubjectAddress) = "Subject"

        override fun extent(address: SubjectAddress) = files[address.path]?.let { JsonPrimitive(it) }
    }

    @Test
    fun anAddressIsTrackedOnceAndRefreshedAsAnObservation() {
        val disk = mutableMapOf("src/App.kt" to "v1")
        val spaces = SubjectSpaces(listOf(Disk(disk)))
        val project = Project()
        val owner = project.actor("owner")
        val address = SubjectAddress.parse("file:src/App.kt")
        val id = spaces.track(owner, address, project.scope, 1).admitted()
        assertEquals(id, spaces.track(owner, address, project.scope, 2).admitted())
        val subject = project.snapshot[id] as Subject
        assertEquals("file:src/App.kt", subject.address)
        assertEquals(Modality.OBSERVED, subject.modality)
        assertEquals(JsonPrimitive("v1"), subject.extent)
        disk["src/App.kt"] = "v2"
        spaces.refresh(owner, id, 3).admitted()
        assertEquals(JsonPrimitive("v2"), project.extent(id))
        assertEquals(id, SubjectSpaces(listOf(Disk(disk))).find(project.snapshot, address))
        assertFailsWith<Refusal> { spaces.track(owner, SubjectAddress.parse("deploy:web"), project.scope, 4) }
        assertEquals(setOf("file"), spaces.schemes)
    }

    @Test
    fun applicationsRegisterTheirOwnSchemesAndDuplicatesAreRefused() {
        val documents = DeclarationSubjects("documents", emptyList())
        val spaces = SubjectSpaces(listOf(documents))
        assertEquals(setOf("documents"), spaces.schemes)
        assertEquals(documents, spaces.adapter(SubjectAddress.parse("documents:chapter:1")))
        assertFailsWith<IllegalArgumentException> { SubjectSpaces(listOf(documents, documents)) }
    }

    @Test
    fun wholeFilesIncludeEveryDeclarationAndTheUnindexedRemainder() {
        val first = DeclarationExtent("a.kt", "first()", 2, 7)
        val second = DeclarationExtent("a.kt", "second()", 10, 15)
        val index = DeclarationSubjects("code", listOf(first, second))
        assertEquals(setOf(index.address(first)), index.region("a.kt", 3..5))
        assertEquals(setOf(index.address(second)), index.region("a.kt", 10..15))
        assertEquals(setOf(index.address(first), index.address(second), index.file("a.kt")), index.region("a.kt", 7..10))
        assertEquals(setOf(index.address(first), index.address(second), index.file("a.kt")), index.region("a.kt"))
        assertEquals(setOf(index.file("unknown.kt")), index.region("unknown.kt", 1..2))
        assertTrue(index.region("a.kt", 7..10).intersect(index.region("a.kt")).isNotEmpty())
        assertTrue(index.region("a.kt", 3..5).intersect(index.region("a.kt", 10..15)).isEmpty())
    }

    @Test
    fun declarationIdentityOutlivesLineMovesAndOverlapsRemainShared() {
        val outer = DeclarationExtent("a.kt", "Outer", 1, 19)
        val member = DeclarationExtent("a.kt", "Outer.member()", 6, 8)
        val second = DeclarationExtent("a.kt", "Outer.second()", 12, 15)
        val index = DeclarationSubjects("code", listOf(outer, member, second))
        val moved = DeclarationSubjects("code", listOf(member.copy(firstLine = 30, lastLine = 32)))
        assertEquals(index.address(member), moved.address(member))
        assertEquals("Declaration", index.level(index.address(member)))
        assertEquals(setOf(index.address(member)), index.region("a.kt", 7..7))
        assertEquals(setOf(index.address(second)), index.region("a.kt", 12..12))
        assertEquals(setOf(index.address(outer)), index.region("a.kt", 3..3))
        assertEquals(setOf(index.address(outer), index.address(member), index.address(second)), index.region("a.kt", 1..19))
    }

    @Test
    fun overlappingDeclarationsBothOwnAnAmbiguousLine() {
        val left = DeclarationExtent("a.kt", "left", 2, 6)
        val right = DeclarationExtent("a.kt", "right", 6, 10)
        val aliases = DeclarationExtent("a.kt", "alias", 6, 10)
        val index = DeclarationSubjects("code", listOf(left, right, aliases))
        assertEquals(setOf(index.address(left), index.address(right), index.address(aliases)), index.region("a.kt", 6..6))
        assertEquals(setOf(index.address(right), index.address(aliases)), index.region("a.kt", 8..8))
    }

    @Test
    fun migratingAWholeFileLeaseKeepsBothDeclarationsProtected() {
        val project = Project()
        val owner = project.actor("owner")
        val holder = project.actor("holder")
        val writer = project.actor("writer")
        val file = project.element("document.kt", "whole file")
        val goal = project.proposition("keep working", query = QueryExpr.Const(Truth.HOLDS))
        val lease = owner.agree(Terms(holder.actor, owner.actor, goal, lease = setOf(file), temporal = Temporal.MAINTAIN), holder)
        val subjects = DeclarationSubjects("code", listOf(
            DeclarationExtent("document.kt", "first()", 2, 5), DeclarationExtent("document.kt", "second()", 7, 9),
        ))
        val region = subjects.region("document.kt").associateBy { project.graph.store.allocate() }
        val added = region.mapValues { (_, address) ->
            Subject(Kind.STATE, address.toString(), subjects.vocabulary, subjects.level(address), subjects.extent(address), project.scope, address = address.toString())
        }
        val migration = Migration(mapOf(file to region.keys))
        val fine = migration.migrate(project.snapshot, added, emptyList(), 2).store
        for (id in region.keys) {
            assertEquals(lease, fine.snapshot().leaseHolder(id))
            val write = Submission(writer.actor, writer.grant, 3, { view -> Patch("write", mapOf(id to view.get<Subject>(id).with("changed"))) })
            assertEquals(Clause.LEASE, fine.trial(write).refusal().clause)
        }
    }

    @Test
    fun trackingOnOnePartitionDoesNotResolveToARowInAnother() {
        val spaces = SubjectSpaces(listOf(Disk(emptyMap())))
        val one = Project()
        val two = Project()
        val first = one.actor("first")
        val second = two.actor("second")
        val a = SubjectAddress.parse("file:a.kt")
        val b = SubjectAddress.parse("file:b.kt")
        val id = spaces.track(first, a, one.scope, 1).admitted()
        assertEquals(id, spaces.track(second, b, two.scope, 1).admitted())
        assertNull(spaces.find(two.snapshot, a))
        val tracked = spaces.track(second, a, two.scope, 2).admitted()
        assertEquals("file:a.kt", (two.snapshot[tracked] as Subject).address)
    }
}
