package dev.shibasis.reaktor.hitl.service

import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.hitl.api.Problem
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeLifecycle
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.hitl.model.CommandStamp
import dev.shibasis.reaktor.state.Move

private const val MAX_COMMAND_KEY = 128
private val commandKeyShape = Regex("[A-Za-z0-9._:-]+")

/** A blank key is an unkeyed command; any other key must be a short opaque token. */
internal fun commandKey(raw: String): String {
    val key = raw.trim()
    if (key.isNotEmpty() && (key.length > MAX_COMMAND_KEY || !commandKeyShape.matches(key))) {
        refuse(Problem.InvalidInput("commandKey"), 400, "A command key is up to 128 letters, digits, or ._:- marks.")
    }
    return key
}

/** One requester's key always names the same challenge, so a producer retrying its open reads what it opened. */
internal fun keyedChallengeId(requester: PrincipalRef, key: String): String =
    "hitl-k-${fnv1a64("${requester.kind.name}:${requester.id}").toULong().toString(HEX)}-$key"

/**
 * The stored challenge already carries this caller's key: the same move replays into the challenge as it stands, and
 * another move reusing the key is refused. Null when the key is new.
 */
internal fun replayedCommand(current: Challenge, operator: Operator, key: String, move: String): Challenge? {
    if (key.isEmpty()) return null
    val stamp = current.command(key, operator.principal) ?: return null
    if (stamp.move != move) {
        refuse(Problem.InvalidInput("commandKey"), 409, "Command key ${stamp.key} already made a ${stamp.move}.")
    }
    return current
}

internal fun Challenge.stamped(key: String, principal: PrincipalRef, move: String): Challenge =
    if (key.isEmpty()) {
        this
    } else {
        copy(commands = (commands + CommandStamp(key, principal, move, revision)).takeLast(Challenge.RETAINED_COMMANDS))
    }

/** A live claim lease reserves the challenge for its holder; the requester may still withdraw it. */
internal fun guardLease(current: Challenge, operator: Operator, move: Move.To<ChallengePhase>, now: Long) {
    val holder = current.leaseHeldAt(now) ?: return
    if (holder == operator.principal) return
    if (move == ChallengeLifecycle.cancel && current.requester == operator.principal) return
    refuse(Problem.Forbidden("claimed"), 403, "Another operator holds this challenge's claim.")
}

private const val HEX = 16
private const val FNV_OFFSET = -0x340d631b7bdddcdbL
private const val FNV_PRIME = 0x100000001b3L

private fun fnv1a64(text: String): Long =
    text.encodeToByteArray().fold(FNV_OFFSET) { hash, byte -> (hash xor (byte.toLong() and 0xff)) * FNV_PRIME }
