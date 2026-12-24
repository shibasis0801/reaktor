package dev.shibasis.reaktor.work.graph.authority

import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Project
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.admitted
import dev.shibasis.reaktor.work.graph.refusal
import kotlin.test.Test
import kotlin.test.assertEquals

class ActingForTest {
    private val project = Project()
    private val client = project.actor("client")
    private val member = project.actor("member", rights = setOf(Right.WRITE, Right.DECIDE, Right.ACCEPT))
    private val pair = project.actor("pair", ActorRole.AGENT, rights = setOf(Right.WRITE))
    private val third = project.actor("third", ActorRole.AGENT, rights = setOf(Right.WRITE))
    private val done = project.flag("done").second

    private fun owedByMember(now: Long) = client.propose(Terms(member.actor, client.actor, done), now).admitted()

    @Test
    fun anActorLetsAnotherActForItWithoutHoldingActFor() {
        val c = owedByMember(1)
        assertEquals("only the debtor commits", pair.commit(c, 2).refusal().reason)
        member.grant(pair.actor, setOf(Right.ACT_FOR), project.scope, 3).admitted()
        pair.commit(c, 4).admitted()
        assertEquals(State.ACTIVE, project.state(c))
    }

    @Test
    fun actingForIsNeverTransitive() {
        member.grant(pair.actor, setOf(Right.ACT_FOR), project.scope, 1).admitted()
        pair.grant(third.actor, setOf(Right.ACT_FOR), project.scope, 2).admitted()
        val c = owedByMember(3)
        assertEquals("only the debtor commits", third.commit(c, 4).refusal().reason)
        pair.commit(c, 5).admitted()
    }

    @Test
    fun otherRightsStillCannotBePassedOn() {
        assertEquals("a grant cannot pass on rights it lacks", pair.grant(third.actor, setOf(Right.DECIDE), project.scope, 1).refusal().reason)
        assertEquals("a grant cannot pass on rights it lacks", pair.grant(third.actor, setOf(Right.ACT_FOR, Right.DECIDE), project.scope, 2).refusal().reason)
        assertEquals("a grant cannot reach beyond its own scope", member.grant(pair.actor, setOf(Right.ACT_FOR), ROOT, 3).refusal().reason)
    }
}
