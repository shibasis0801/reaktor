package dev.shibasis.reaktor.conductor.local.stream

import dev.shibasis.reaktor.state.StateMachine
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Serializable
enum class StreamPhase {
    Opening,
    Streaming,
    AwaitingTools,
    ExecutingTools,
    Completed,
    Failed,
}

/**
 * Explicit lifecycle governing one local model turn loop across SSE stream opening, token
 * streaming, streamed tool-call assembly, workspace tool execution, and terminal outcomes.
 */
object StreamLifecycle : StateMachine<StreamPhase>(
    states = StreamPhase.entries,
    entry = setOf(StreamPhase.Opening),
    finals = setOf(StreamPhase.Completed, StreamPhase.Failed),
    inFlight = setOf(
        StreamPhase.Opening,
        StreamPhase.Streaming,
        StreamPhase.AwaitingTools,
        StreamPhase.ExecutingTools,
    ),
) {
    val connected by move(StreamPhase.Opening, into = StreamPhase.Streaming)
    val openTimeout by move(StreamPhase.Opening, into = StreamPhase.Failed, after = 30.seconds)
    val toolCallsReady by move(StreamPhase.Streaming, into = StreamPhase.AwaitingTools)
    val streamTimeout by move(StreamPhase.Streaming, into = StreamPhase.Failed, after = 10.minutes)
    val executeTools by move(StreamPhase.AwaitingTools, into = StreamPhase.ExecutingTools)
    val dispatchTimeout by move(StreamPhase.AwaitingTools, into = StreamPhase.Failed, after = 30.seconds)
    val toolsFinished by move(StreamPhase.ExecutingTools, into = StreamPhase.Opening)
    val toolTimeout by move(StreamPhase.ExecutingTools, into = StreamPhase.Failed, after = 2.minutes)
    val finish by move(StreamPhase.Streaming, into = StreamPhase.Completed)
    val fail by move(
        setOf(
            StreamPhase.Opening,
            StreamPhase.Streaming,
            StreamPhase.AwaitingTools,
            StreamPhase.ExecutingTools,
        ),
        into = StreamPhase.Failed,
    )
}
