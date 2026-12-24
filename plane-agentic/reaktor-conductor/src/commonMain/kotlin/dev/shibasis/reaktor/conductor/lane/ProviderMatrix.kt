package dev.shibasis.reaktor.conductor.lane

import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.AgentOutcome
import dev.shibasis.reaktor.conductor.CommandOutcome
import dev.shibasis.reaktor.conductor.ProviderSession
import dev.shibasis.reaktor.conductor.UNKNOWN_OUTCOME
import dev.shibasis.reaktor.conductor.placement.PlacementControls
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.state.MachinePosition
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.deadline
import kotlinx.serialization.Serializable

/** A control a person or policy applies to a live turn, by the name [PlacementControls] gives it. */
@Serializable
enum class LaneControl(val wire: String) {
    Start("start"),
    Steer("steer"),
    Interrupt("interrupt"),
    CommandApproval("commandApproval"),
    FileApproval("fileApproval"),
    Questions("questions"),
    Permissions("permissions"),
    Elicitation("elicitation"),
}

/** A way a turn that left the host goes wrong. */
@Serializable
enum class LaneFailure {
    /** The host restarted while the turn was unfinished. */
    HostRestart,

    /** A rejoin after a restart did not reach the vendor session in time. */
    ReconnectLapsed,

    /** The vendor session ended without reporting an outcome. */
    SilentEnd,

    /** The vendor never bound a session for the dispatched turn. */
    PickupLapsed,

    /** The turn stopped reporting progress and never resumed. */
    StallLapsed,

    /** A drain did not finish in time. */
    DrainTimeout,

    /** Someone asked to stop the turn. */
    Interrupt,
}

/** Where a failure leaves a lane that was in [from], whether its turn is ever sent again, and the reason it gives. */
@Serializable
data class FailureHandling(
    val failure: LaneFailure,
    val from: LanePhase,
    val lands: LanePhase,
    val resent: Boolean,
    val why: String,
)

/** How a vendor session shows outside Hangar: the native address prefix its run handle publishes, if any. */
@Serializable
data class SessionVisibility(val state: NativeAddressState, val prefix: String? = null)

/**
 * One provider on one surface, starting a turn or [resuming] a session the vendor already holds.
 *
 * A cell that is not [available] offers no control and says why in [refusal]. [schema] says whether placement takes a
 * turn that demands a response schema here; null means the harness declares nothing about it.
 */
@Serializable
data class ProviderCell(
    val provider: HarnessProvider,
    val surface: PlacementSurface,
    val resuming: Boolean,
    val available: Boolean,
    val supported: List<LaneControl>,
    val failures: List<FailureHandling>,
    val visibility: SessionVisibility,
    val schema: Boolean? = null,
    val refusal: String? = null,
) {
    val unsupported: List<LaneControl> get() = LaneControl.entries - supported.toSet()

    val rejoins: Boolean get() = handling(LaneFailure.HostRestart)?.lands == LanePhase.Reconnecting

    fun supports(control: LaneControl): Boolean = control in supported

    fun handling(failure: LaneFailure): FailureHandling? = failures.firstOrNull { it.failure == failure }

    val line: String get() {
        val name = "${provider.name} ${surface.name.lowercase()}" + if (resuming) ", resuming" else ""
        if (!available) return "$name: unavailable; ${refusal.orEmpty()}"
        val restart = handling(LaneFailure.HostRestart)?.let { "a restart leaves it ${it.lands}: ${it.why}" }
        val shows = visibility.prefix?.let { "sessions show as $it:<id>" } ?: "sessions publish no native address"
        val takes = when (schema) {
            true -> "takes a response schema"
            false -> "refuses a response schema"
            null -> "declares no response schema support"
        }
        return "$name: ${supported.joinToString(", ") { it.wire }}; $restart; $shows; $takes"
    }
}

/**
 * Provider × workspace × control × failure compatibility, derived rather than declared.
 *
 * Controls are the ones [PlacementControls] grants the surface. Every failure is driven through a probe lane under
 * [LaneLifecycle] and [LaneRecovery], so a cell reports what the lane machinery does, never what a table hopes it does,
 * and no failure re-sends a turn that left the host. What placement refuses is the one declared column: each adapter's
 * own placement is checked against it.
 */
@Serializable
data class ProviderMatrix(val cells: List<ProviderCell>) {
    fun cell(provider: HarnessProvider, surface: PlacementSurface, resuming: Boolean = false): ProviderCell =
        cells.first { it.provider == provider && it.surface == surface && it.resuming == resuming }

    /** One line a cell; a resuming cell is listed only where it differs from starting a turn on that surface. */
    fun describe(): List<String> = cells.filter { entry ->
        !entry.resuming || entry.copy(resuming = false) != cell(entry.provider, entry.surface)
    }.map { it.line }

    companion object {
        const val CUSTOM_DESKTOP = "a custom harness declares no desktop app, so it runs managed"

        fun of(): ProviderMatrix = ProviderMatrix(HarnessProvider.entries.flatMap { provider ->
            PlacementSurface.entries.flatMap { surface -> listOf(false, true).map { probe(provider, surface, it) } }
        })

        /** Whether placement takes a turn that demands a response schema; each adapter's own `place` is the proof. */
        fun schema(provider: HarnessProvider, surface: PlacementSurface): Boolean? = when (provider) {
            HarnessProvider.Claude, HarnessProvider.Codex -> surface == PlacementSurface.Managed
            HarnessProvider.Antigravity -> false
            HarnessProvider.Custom -> null
        }

        private fun probe(provider: HarnessProvider, surface: PlacementSurface, resuming: Boolean): ProviderCell {
            val takes = schema(provider, surface)
            if (provider == HarnessProvider.Custom && surface == PlacementSurface.Desktop) {
                return ProviderCell(provider, surface, resuming, available = false, supported = emptyList(),
                    failures = emptyList(), visibility = SessionVisibility(NativeAddressState.Unavailable),
                    schema = takes, refusal = CUSTOM_DESKTOP)
            }
            val runtime = provider.toRuntimeKind()
            val wires = PlacementControls.supported(runtime, surface, resuming)
            val supported = LaneControl.entries.filter { it.wire in wires }
            val dispatched = HarnessLane(ProbeId, provider, ProbeRoot, ProbeId,
                customProviderName = ProbeId.takeIf { provider == HarnessProvider.Custom },
                surface = surface, resuming = resuming)
                .attachHandle(RunHandle(ProbeId, ProbeRoot, ProbeId, provider = runtime))
                .acquireLease(ProbeId, at = 0L)
                .dispatch(at = 0L)
            val bound = AgentEvent.Started(ProbeAgent, ProviderSession(runtime, ProbeId))
            val running = dispatched.observe(bound, TranscriptCursor(ProbeId, 1L), at = 1L)
            val handle = requireNotNull(running.runHandle)
            return ProviderCell(provider, surface, resuming, available = true, supported = supported,
                failures = failures(dispatched, running, LaneControl.Interrupt in supported),
                visibility = SessionVisibility(handle.nativeAddressState, handle.nativeAddress?.substringBefore(':')),
                schema = takes)
        }

        private fun failures(
            dispatched: HarnessLane,
            running: HarnessLane,
            interruptible: Boolean,
        ): List<FailureHandling> {
            val restarted = LaneRecovery.recover(running, at = 2L)
            val silence = AgentOutcome(ProbeAgent, "", ok = false, failure = Silent,
                attributes = mapOf(UNKNOWN_OUTCOME to "true"))
            val silent = running.observe(AgentEvent.Finished(ProbeAgent, silence), TranscriptCursor(ProbeId, 2L), 2L)
            val surface = "${running.provider.name} ${running.surface.name.lowercase()}"
            val stop = if (interruptible) CommandOutcome.Accepted else CommandOutcome.Unsupported(surface)
            val interrupt = when (val outcome = LaneRecovery.interrupted(running, stop, at = 2L)) {
                is LaneTransitionOutcome.Advanced -> handled(LaneFailure.Interrupt, running, outcome.lane)
                is LaneTransitionOutcome.Refused ->
                    FailureHandling(LaneFailure.Interrupt, running.phase, running.phase, false, outcome.reason)
            }
            return listOfNotNull(
                handled(LaneFailure.HostRestart, running, restarted.lane, restarted.plan),
                restarted.lane.takeIf { it.phase == LanePhase.Reconnecting }?.let {
                    handled(LaneFailure.ReconnectLapsed, it, it.fire(LaneLifecycle.reconnectLapsed))
                },
                handled(LaneFailure.SilentEnd, running, silent),
                handled(LaneFailure.PickupLapsed, dispatched, dispatched.fire(LaneLifecycle.pickupLapsed)),
                handled(LaneFailure.StallLapsed, running,
                    running.fire(LaneLifecycle.stall).fire(LaneLifecycle.stallLapsed)),
                handled(LaneFailure.DrainTimeout, running,
                    running.beginDrain(at = 2L).fire(LaneLifecycle.drainTimeout)),
                interrupt,
            )
        }

        private fun handled(
            failure: LaneFailure,
            from: HarnessLane,
            lands: HarnessLane,
            plan: LaneRecoveryPlan = LaneRecovery.plan(lands),
        ) = FailureHandling(failure, from.phase, lands.phase, plan == LaneRecoveryPlan.Redispatch,
            lands.reason ?: lands.phase.name)

        /** Fires [move] at the deadline the lane's phase armed, as a restored timer would. */
        private fun HarnessLane.fire(move: Move.To<LanePhase>): HarnessLane =
            timed(MachinePosition(LaneLifecycle.step(phase, move), visit + 1, move, move.deadline(enteredAtMillis)))

        private const val ProbeId = "matrix-probe"
        private const val ProbeRoot = "matrix/probe"
        private const val Silent = "The session ended without an outcome"
        private val ProbeAgent = AgentId(ProbeId)
    }
}
