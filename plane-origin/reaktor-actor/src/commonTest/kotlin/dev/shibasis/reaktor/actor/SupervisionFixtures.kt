package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.graph.Reaktor
import dev.shibasis.reaktor.graph.core.Graph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestDispatcher
import kotlin.time.Duration

internal sealed interface WorkMsg {
    data object Fail : WorkMsg
    data class Note(val label: String) : WorkMsg
    data class Hold(val gate: CompletableDeferred<Unit>) : WorkMsg
    data class Ping(val reply: Reply<Int>) : WorkMsg
    data class Keep(val reply: Reply<String>) : WorkMsg
    data class Later(val gate: CompletableDeferred<Unit>) : WorkMsg
    data class Arrived(val incarnation: Long) : WorkMsg
    data class Await(val gate: CompletableDeferred<Unit>, val reply: Reply<Int>) : WorkMsg
}

internal class RecordingActor(
    graph: Graph,
    key: ActorKey<WorkMsg>,
    restartPolicy: ActorRestartPolicy = ActorRestartPolicy(initialBackoff = Duration.ZERO, maxBackoff = Duration.ZERO),
    private val failStarts: Int = 0,
    private val failStops: Int = 0,
) : ActorNode<WorkMsg>(graph, key, restartPolicy = restartPolicy) {
    val notes = mutableListOf<String>()
    val arrivals = mutableListOf<Long>()
    var starts = 0
    var resets = 0
    var kept: Reply<String>? = null
    var interrupted = 0
    val stoppedIncarnations = mutableListOf<Long>()

    override suspend fun preStart() {
        starts += 1
        check(starts > failStarts) { "start $starts refused" }
    }

    override suspend fun postStop() {
        stoppedIncarnations += incarnation
        check(stoppedIncarnations.size > failStops) { "stop ${stoppedIncarnations.size} refused" }
    }

    override suspend fun resetState() {
        resets += 1
        notes.clear()
    }

    override suspend fun receive(message: WorkMsg) {
        when (message) {
            WorkMsg.Fail -> error("turn failed")
            is WorkMsg.Note -> notes += message.label
            is WorkMsg.Hold -> held(message.gate)
            is WorkMsg.Ping -> message.reply.complete(notes.size)
            is WorkMsg.Keep -> kept = message.reply
            is WorkMsg.Later -> later(message)
            is WorkMsg.Arrived -> arrivals += message.incarnation
            is WorkMsg.Await -> awaited(message)
        }
    }

    private suspend fun held(gate: CompletableDeferred<Unit>) {
        try {
            gate.await()
        } finally {
            if (!gate.isCompleted) interrupted += 1
        }
    }

    private suspend fun awaited(message: WorkMsg.Await) {
        held(message.gate)
        message.reply.complete(notes.size)
    }

    private fun later(message: WorkMsg.Later) {
        val askedIn = incarnation
        pipeTo({ message.gate.await() }) { WorkMsg.Arrived(askedIn) }
    }
}

internal fun actorGraph(dispatcher: TestDispatcher): Graph {
    Reaktor.web()
    return Graph(dispatcher = dispatcher)
}
