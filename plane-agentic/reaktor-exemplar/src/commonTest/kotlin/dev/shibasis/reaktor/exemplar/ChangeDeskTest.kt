package dev.shibasis.reaktor.exemplar

import dev.shibasis.reaktor.actor.ActorStatus
import dev.shibasis.reaktor.actor.ActorStoppedException
import dev.shibasis.reaktor.actor.StopMode
import dev.shibasis.reaktor.actor.provides
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.exemplar.agentic.BindingPack
import dev.shibasis.reaktor.exemplar.agentic.ChangeDesk
import dev.shibasis.reaktor.exemplar.agentic.ChangeDeskKey
import dev.shibasis.reaktor.exemplar.agentic.CheckPack
import dev.shibasis.reaktor.exemplar.agentic.DeclaredEffectPack
import dev.shibasis.reaktor.exemplar.agentic.DeskCommand
import dev.shibasis.reaktor.exemplar.agentic.NoEnrolledPresence
import dev.shibasis.reaktor.exemplar.agentic.PackNode
import dev.shibasis.reaktor.exemplar.agentic.ProposedChange
import dev.shibasis.reaktor.exemplar.agentic.RELEASE_CHECKS
import dev.shibasis.reaktor.exemplar.agentic.RunPhase
import dev.shibasis.reaktor.exemplar.agentic.Settlement
import dev.shibasis.reaktor.exemplar.runtime.AppGraphs
import dev.shibasis.reaktor.exemplar.runtime.startAppGraphs
import dev.shibasis.reaktor.graph.Reaktor
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.wire
import dev.shibasis.reaktor.graph.core.wiringReport
import dev.shibasis.reaktor.portgraph.port.Offer
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.CallerProof
import dev.shibasis.reaktor.tooling.mcp.door.MandatoryProductionRedList
import dev.shibasis.reaktor.tooling.mcp.door.OperationSeatPolicy
import dev.shibasis.reaktor.tooling.mcp.door.PresenceAttestation
import dev.shibasis.reaktor.tooling.mcp.door.PresenceVerifier
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import dev.shibasis.reaktor.tooling.mcp.door.SeatMode
import dev.shibasis.reaktor.tooling.operation.Access
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val PLAY_DIGEST = "sha256:play-release"
private const val PINNED_KEY = "desk-secure-enclave"

private val playRelease = ProposedChange(
    id = "play-1.0",
    effect = SafetyClass.ProductionReversibleWrite,
    action = ProductionAction.PlayStoreRelease,
    bindingDigest = PLAY_DIGEST,
)

private val pinnedHardware = PresenceVerifier { proof, digest ->
    proof is CallerProof.DesktopTouchId &&
        proof.attestation.keyId == PINNED_KEY &&
        proof.attestation.bindingDigest == digest
}

private fun touchId(digest: String) = CallerProof.DesktopTouchId(
    PresenceAttestation(
        principalId = "owner",
        keyId = PINNED_KEY,
        bindingDigest = digest,
        nonce = "host-nonce-1",
        signature = "es256-signature",
        attestedAtEpochMillis = 0L,
    ),
)

private fun sourceEdit(id: String) = ProposedChange(id, SafetyClass.SourceWrite, bindingDigest = "sha256:$id")

private fun TestScope.exemplar(presence: PresenceVerifier = NoEnrolledPresence): AppGraphs = startAppGraphs(
    database = MemoryObjectDatabase(),
    dispatcher = StandardTestDispatcher(testScheduler),
    presence = presence,
)

@OptIn(ExperimentalCoroutinesApi::class)
class ChangeDeskTest {
    @Test
    fun releasePacksFanInByPriorityAndFullAccessAppliesOrdinaryChangesWithoutAPrompt() = runTest {
        val app = exemplar()
        try {
            val desk = requireNotNull(app.changeDesk)
            assertTrue(app.root.wiringReport().isFullyWired)
            assertEquals(listOf(BindingPack, DeclaredEffectPack), desk.packs.all())

            desk.send(DeskCommand.Propose(ProposedChange("blind", SafetyClass.UnknownRemoteEffect)))
            desk.send(DeskCommand.Propose(sourceEdit("refactor")))
            advanceUntilIdle()

            val (rejected, applied) = desk.data.settlements
            assertEquals("binding", assertIs<Settlement.Rejected>(rejected).finding.substringBefore(':'))
            assertEquals(Settlement.Applied("refactor"), applied)
            assertEquals(Access.Ask, OperationSeatPolicy(SeatMode.Guarded).access(SafetyClass.SourceWrite))
        } finally {
            app.close()
        }
    }

    @Test
    fun aRedListReleaseWaitsForHardwarePresenceBoundToItAndLapsesWithoutIt() = runTest {
        val app = exemplar(presence = pinnedHardware)
        try {
            val desk = requireNotNull(app.changeDesk)
            assertTrue(MandatoryProductionRedList.requiresPresence(playRelease.action))

            desk.send(DeskCommand.Propose(playRelease))
            desk.send(DeskCommand.Propose(sourceEdit("refactor")))
            desk.send(DeskCommand.Confirm(CallerProof.LocalUserClick("owner", PLAY_DIGEST, "click-1")))
            desk.send(DeskCommand.Confirm(touchId("sha256:another-change")))
            runCurrent()
            assertEquals(RunPhase.AwaitingPresence, desk.state, "a click or a foreign binding is not enough")
            assertEquals(Settlement.TurnedAway("refactor", heldId = "play-1.0"), desk.data.settlements.single())

            desk.send(DeskCommand.Confirm(touchId(PLAY_DIGEST)))
            runCurrent()
            assertEquals(Settlement.Applied("play-1.0", withPresence = true), desk.data.settlements.last())

            desk.send(DeskCommand.Propose(playRelease.copy(id = "play-1.1")))
            runCurrent()
            advanceTimeBy(15.minutes - 1.milliseconds)
            runCurrent()
            assertEquals(RunPhase.AwaitingPresence, desk.state)

            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertEquals(Settlement.Lapsed("play-1.1"), desk.data.settlements.last())
        } finally {
            app.close()
        }
    }

    @Test
    fun drainingTheDeskSettlesWhatIsQueuedThenRefusesNewChanges() = runTest {
        val app = exemplar()
        try {
            val desk = requireNotNull(app.changeDesk)
            desk.send(DeskCommand.Propose(sourceEdit("first")))
            desk.send(DeskCommand.Propose(sourceEdit("second")))
            desk.stop(StopMode.Drain(within = 5.seconds))

            assertEquals(listOf("first", "second"), desk.data.settlements.map { it.changeId })
            assertEquals(ActorStatus.Stopped, desk.status.value)
            assertFailsWith<ActorStoppedException> { desk.send(DeskCommand.Propose(sourceEdit("late"))) }
        } finally {
            app.close()
        }
    }

    @Test
    fun aDeskGathersOnlyThePacksOfferedInItsOwnPartition() = runTest {
        Reaktor.web()
        val graph = Graph(dispatcher = StandardTestDispatcher(testScheduler), label = "partitions")
        try {
            val previewOnly = CheckPack { "preview builds never ship" }
            graph.Node { PackNode(it, "preview-only", Offer(partition = "preview", priority = 1_000), previewOnly) }
            graph.Node { PackNode(it, "binding", Offer(RELEASE_CHECKS, priority = 100), BindingPack) }
            val desk = graph.provides(ChangeDeskKey) { ChangeDesk(it, NoEnrolledPresence) }
            graph.wire()

            assertEquals(listOf(BindingPack), desk.packs.all())
        } finally {
            graph.close()
        }
    }
}
