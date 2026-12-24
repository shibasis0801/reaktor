package dev.shibasis.reaktor.tooling.runs

import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.tooling.operation.Describe
import dev.shibasis.reaktor.tooling.operation.Subject
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.seconds

@Serializable
enum class OperationalRunStatus {
    Planned,
    AwaitingApproval,
    Queued,
    Running,
    Succeeded,
    Failed,
    Cancelled,
    Blocked,
    Unknown,
}

@Serializable
data class RunQuery(
    val limit: Int = 20,
    @Describe("Only runs in this state") val status: OperationalRunStatus? = null,
)

@Serializable
data class RunRef(@Subject @Describe("Run id from run.list") val run: String)

@Serializable
data class RunWait(@Subject @Describe("Run id from run.list") val run: String, @Describe("Up to 25; call run.wait again while the run is unfinished") val timeoutSeconds: Int = 25)

@Serializable
data class RunLogs(
    @Subject @Describe("Run id from run.list") val run: String,
    @Describe("Only lines after this sequence number") val after: Long = -1,
    val limit: Int = 200,
)

@Serializable
data class RunCursor(
    @Subject @Describe("Run id from run.list") val run: String,
    @Describe("The cursor of the previous page, or -1 to start at the oldest retained line") val after: Long = -1,
    @Describe("Most lines in one page, 1 to 1000") val limit: Int = 200,
)

/**
 * One run without its output, then the retained output lines published after a cursor, in publication order.
 * Sequences are unique but neither contiguous nor always increasing, so [cursor] names the last line returned rather
 * than a bound. [gap] means the cursor's line is no longer retained: the page restarts at the oldest retained line and
 * lines before it may have been dropped. A follower is done after a [terminal] page without [more].
 */
@Serializable
data class RunPage(
    val run: JsonObject,
    val revision: Long,
    val events: List<JsonElement>,
    val cursor: Long,
    val more: Boolean,
    val terminal: Boolean,
    val gap: Boolean = false,
)

open class RunsApi : Service("reaktor.run") {
    open val list by call<RunQuery, List<JsonObject>>(effect = Effect.ReadOnly, summary = "Recent runs, newest first, with their state.")
    open val show by call<RunRef, JsonObject>(effect = Effect.ReadOnly, summary = "One run with its outcome, artifacts and output.")
    open val logs by call<RunLogs, List<JsonElement>>(effect = Effect.ReadOnly, summary = "A run's output lines after a sequence number.")
    open val page by call<RunCursor, RunPage>(
        effect = Effect.ReadOnly,
        summary = "One bounded read of a run's state and output after a cursor. Repeat at once while more is true.",
    )
    open val wait by call<RunWait, JsonObject>(effect = Effect.ReadOnly, deadline = 30.seconds, summary = "Waits up to 25 seconds for a run to finish and returns it; call it again while the run is unfinished. One wait runs at a time, and a second returns the run at once.")
    open val cancel by call<RunRef, Boolean>(effect = Effect.LocalEphemeral, summary = "Asks a running operation to stop; run.show reports when it has.")
}
