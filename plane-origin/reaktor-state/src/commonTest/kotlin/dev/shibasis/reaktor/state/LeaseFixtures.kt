package dev.shibasis.reaktor.state

import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal enum class LeasePhase {
    Idle,
    Leased,
    Expired,
    Probing,
    Released,
}

internal class LeaseMachine : StateMachine<LeasePhase>(
    states = LeasePhase.entries,
    entry = setOf(LeasePhase.Idle),
    finals = setOf(LeasePhase.Released),
    inFlight = setOf(LeasePhase.Leased, LeasePhase.Probing),
    name = "LeaseMachine",
) {
    val take by move(LeasePhase.Idle, into = LeasePhase.Leased)
    val renew by move(LeasePhase.Leased, into = LeasePhase.Leased)
    val release by move(setOf(LeasePhase.Idle, LeasePhase.Leased), into = LeasePhase.Released)
    val lapse by move(LeasePhase.Leased, into = LeasePhase.Expired, after = 30.seconds)
    val probe by move(LeasePhase.Expired, into = LeasePhase.Probing)
    val settle by move(LeasePhase.Probing, into = setOf(LeasePhase.Idle, LeasePhase.Released), after = 1.minutes)
    val retire by move(LeasePhase.Expired, into = LeasePhase.Released)
}

internal enum class Spin {
    Start,
    Left,
    Right,
    Done,
}
