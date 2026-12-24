package dev.shibasis.reaktor.hitl

import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.hitl.api.ChallengeService
import dev.shibasis.reaktor.hitl.api.ClaimChallenge
import dev.shibasis.reaktor.hitl.api.OpenChallenge
import dev.shibasis.reaktor.hitl.api.ResolveChallenge
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeKind
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.hitl.model.ChallengeSource
import dev.shibasis.reaktor.hitl.model.SettlementReceipt
import dev.shibasis.reaktor.hitl.service.ChallengeServer
import dev.shibasis.reaktor.hitl.service.Operator
import dev.shibasis.reaktor.hitl.store.ChallengeStore
import dev.shibasis.reaktor.service.contract.LocalLink
import dev.shibasis.reaktor.service.contract.over
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class ChallengeTraceTest {
    @Test
    fun independentResolutionEmitsAReplayableTrace() = runTest {
        val trace = ChallengeTrace()
        val opened = trace.open()
        trace.actor = Operator("reviewer", "Reviewer", "ops")
        trace.now = opened.expiresAtMillis - 1
        val claimed = trace.client.claim(ClaimChallenge(opened.id, opened.revision))
        trace.record("Claim", trace.actor.id, claimed, trace.attempt(opened))
        val resolved = trace.client.resolve(ResolveChallenge(claimed.id, expectedRevision = claimed.revision))
        trace.record("Resolve", trace.actor.id, resolved, trace.attempt(claimed))
        trace.finish("independent-resolution", resolved, ChallengePhase.Resolved)
    }

    @Test
    fun timerExpiryEmitsAReplayableTrace() = runTest {
        val trace = ChallengeTrace()
        val opened = trace.open()
        trace.now = opened.expiresAtMillis
        val expired = trace.server.expireDue(trace.now).single()
        trace.record("Expire", "timer", expired, trace.attempt(opened))
        trace.finish("timer-expiry", expired, ChallengePhase.Expired)
    }

    @Test
    fun bindingChangeEmitsAReplayableTrace() = runTest {
        val trace = ChallengeTrace()
        val source = ChallengeSource("workflow", "step", "binding-a")
        val opened = trace.open(source)
        val replacement = source.copy(bindingDigest = "binding-b")
        val superseded = trace.server.supersedeBinding(replacement).single()
        val args = buildJsonObject {
            put("expectedRevision", opened.revision)
            put("binding", replacement.bindingDigest)
        }
        trace.record("Supersede", "workflow", superseded, args)
        trace.finish("binding-supersession", superseded, ChallengePhase.Superseded)
    }
}

private class ChallengeTrace {
    var actor = Operator("requester", "Requester", "ops")
    var now = 0L

    private val events = mutableListOf<JsonObject>()
    private val settlements = mutableListOf<SettlementReceipt>()
    val server = ChallengeServer(
        store = ChallengeStore(MemoryObjectDatabase()),
        gate = { actor },
        pushDispatch = { record("Init", actor.id, it) },
        signalSink = { settlements += it },
        clock = { now },
    )
    val client = ChallengeService() over LocalLink(server)

    suspend fun open(source: ChallengeSource? = null): Challenge {
        val request = OpenChallenge(ChallengeKind.Approval, "Review change", ttlMillis = 30_000, source = source)
        return client.open(request).also { record("Notify", "push", it) }
    }

    fun attempt(before: Challenge): JsonObject = buildJsonObject {
        put("expectedRevision", before.revision)
        put("now", now)
    }

    fun record(action: String, actor: String, challenge: Challenge, args: JsonObject? = null) {
        events += buildJsonObject {
            put("schemaVersion", "reaktor.formal.trace/v1")
            put("seq", events.size)
            put("module", "reaktor-hitl")
            put("spec", "ChallengeLifecycle")
            put("action", action)
            put("actor", actor)
            if (args != null) put("args", args)
            putJsonObject("state") {
                put("phase", challenge.phase.name)
                put("revision", challenge.revision)
                put("settlements", settlements.count { it.challengeId == challenge.id })
                put("settledBy", challenge.resolvedPrincipal?.id.orEmpty())
            }
        }
    }

    fun finish(name: String, terminal: Challenge, phase: ChallengePhase) {
        assertEquals(phase, terminal.phase)
        assertEquals(listOf(SettlementReceipt.of(terminal)), settlements)
        val directory = File("build/formal-traces").apply { mkdirs() }
        directory.resolve("$name.jsonl").writeText(events.joinToString(separator = "\n", postfix = "\n"))
    }
}
