package dev.shibasis.reaktor.remote.protocol

import dev.shibasis.reaktor.state.StateMachine

enum class SessionPhase {
    NEW,
    HELLO_SENT,
    HELLO_RECEIVED,
    AUTHENTICATING,
    PEER_VERIFIED,
    ACTIVE,
    DRAINING,
    FENCED,
    CLOSED,
}

object SessionLifecycle : StateMachine<SessionPhase>(
    states = SessionPhase.entries,
    entry = setOf(SessionPhase.NEW),
    finals = setOf(SessionPhase.CLOSED),
) {
    val hello by move(
        SessionPhase.NEW to SessionPhase.HELLO_SENT,
        SessionPhase.HELLO_RECEIVED to SessionPhase.AUTHENTICATING,
        SessionPhase.PEER_VERIFIED to SessionPhase.ACTIVE,
    )
    val receive by move(
        SessionPhase.NEW to SessionPhase.HELLO_RECEIVED,
        SessionPhase.HELLO_SENT to SessionPhase.AUTHENTICATING,
    )
    val authenticate by move(
        SessionPhase.HELLO_RECEIVED to SessionPhase.PEER_VERIFIED,
        SessionPhase.AUTHENTICATING to SessionPhase.ACTIVE,
    )
    val drain by move(SessionPhase.ACTIVE, SessionPhase.DRAINING)
    val fence by move(
        SessionPhase.entries.filter { it != SessionPhase.CLOSED && it != SessionPhase.FENCED }.toSet(),
        SessionPhase.FENCED,
    )
    val close by move(SessionPhase.entries.filter { it != SessionPhase.CLOSED }.toSet(), SessionPhase.CLOSED)
}

sealed interface Authentication {
    data class Accepted(val epoch: Long) : Authentication
    data object Rejected : Authentication
}

sealed interface SessionEvent {
    data class Authenticate(val peer: Hello) : SessionEvent
    data class Frame(val frame: RffiFrame) : SessionEvent
    data class Draining(val goAway: GoAway) : SessionEvent
    data class Rejected(val status: Int) : SessionEvent
}

data class Negotiated(val protocol: Int, val capabilities: Long, val limits: SessionLimits, val epoch: Long)
