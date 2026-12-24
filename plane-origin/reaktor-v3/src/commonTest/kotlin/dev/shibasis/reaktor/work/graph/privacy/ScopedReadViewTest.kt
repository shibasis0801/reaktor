package dev.shibasis.reaktor.work.graph.privacy

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.refusal
import dev.shibasis.reaktor.work.graph.set
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScopedReadViewTest {
    @Test
    fun lookupAndEnumerationOnlyExposeTheRequestedSubtree() {
        val project = Project()
        val reader = project.actor("reader", rights = setOf(Right.READ))
        val store = project.graph.store
        val child = project.engine.add(Scope("child", project.scope), 0).admitted()
        val nested = project.engine.add(Scope("nested", child), 0).admitted()
        val visible = project.engine.add(Resource("visible", 1, nested), 0).admitted()
        val hidden = project.engine.add(Resource("hidden", 1, project.scope), 0).admitted()
        val view = store.readView(reader.actor, reader.grant, child)
        assertEquals(listOf(child, nested, visible), view.elements().map { it.id })
        assertEquals(project.snapshot[visible], view[visible])
        assertNull(view[hidden])
        assertNull(view[project.scope])
        assertNull(view[store.allocate()])
        assertTrue(store.readView(reader.actor, reader.grant, ROOT).elements().isEmpty())
        assertEquals(Clause.AUTHORITY, reader.add(Resource("denied", 1, child), 0).refusal().clause)
    }

    @Test
    fun rightsAreExplicitAndTheCallerCannotMutateGrantCollections() {
        val project = Project()
        val reader = project.actor("reader", rights = setOf(Right.READ))
        val writer = project.actor("writer", rights = setOf(Right.WRITE))
        val store = project.graph.store
        assertNull(store.readView(writer.actor, writer.grant, project.scope)[reader.actor])
        assertNull(store.readView(writer.actor, reader.grant, project.scope)[reader.actor])
        val view = store.readView(reader.actor, reader.grant, project.scope)
        val copy = view[reader.grant] as Grants
        val original = project.snapshot[reader.grant] as Grants
        assertEquals(original, copy)
        assertNotSame(original.rights, copy.rights)
        writer.grant(reader.actor, setOf(Right.READ), project.scope, 0).refusal()
    }

    @Test
    fun previouslyIssuedViewsRespectParentRevocationAndChangingCredentials() {
        val project = Project()
        val (flag, condition) = project.flag("valid", true)
        val rights = setOf(Right.READ)
        val issuer = project.actor("issuer", rights = rights, condition = condition)
        val reader = project.actor("reader", rights = emptySet())
        val grant = issuer.grant(reader.actor, rights, project.scope, 0).admitted()
        val view = project.graph.store.readView(reader.actor, grant, project.scope)
        assertNotNull(view[flag])
        project.engine.set(flag, false, 1).admitted()
        assertTrue(view.elements().isEmpty())
        project.engine.set(flag, true, 2).admitted()
        assertNotNull(view[flag])
        project.engine.revoke(issuer.grant, 3).admitted()
        assertNull(view[flag])
    }

    @Test
    fun movingTheDelegatedScopeOutsideItsIssuerRevokesVisibility() {
        val project = Project()
        val issuer = project.actor("issuer", rights = setOf(Right.READ))
        val reader = project.actor("reader", rights = emptySet())
        val child = project.engine.add(Scope("child", project.scope), 0).admitted()
        val grant = issuer.grant(reader.actor, setOf(Right.READ), child, 0).admitted()
        val view = project.graph.store.readView(reader.actor, grant, child)
        assertNotNull(view[child])
        project.engine.write(child, 1) { Scope("child", ROOT) }.admitted()
        assertNull(view[child])
    }

    @Test
    fun expiryUsesTheOwnerClockAndBudgetExhaustionFailsClosed() {
        var now = 0L
        val project = Project(clock = { now })
        val reader = project.actor("reader", rights = setOf(Right.READ), expiry = 2)
        val view = project.graph.store.readView(reader.actor, reader.grant, project.scope)
        assertNotNull(view[reader.actor])
        now = 2
        assertNull(view[reader.actor])
        now = 0
        assertNull(view[reader.actor])
        val limited = Project(budget = 1)
        val actor = limited.actor("reader", rights = setOf(Right.READ))
        assertTrue(limited.graph.store.readView(actor.actor, actor.grant, limited.scope).elements().isEmpty())
    }
}
