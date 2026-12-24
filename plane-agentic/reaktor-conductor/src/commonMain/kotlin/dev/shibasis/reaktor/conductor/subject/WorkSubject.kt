package dev.shibasis.reaktor.conductor.subject

import dev.shibasis.reaktor.conductor.workspace.AgentTaskTarget
import dev.shibasis.reaktor.conductor.workspace.BoardRefs
import dev.shibasis.reaktor.conductor.workspace.BoardTask
import dev.shibasis.reaktor.conductor.workspace.board.AgentTaskEvidence
import kotlinx.serialization.Serializable

@Serializable
data class WorkSubject(
    val planItem: String? = null,
    val graph: String? = null,
    val task: String? = null,
    val attempt: Int? = null,
    val run: String? = null,
    val evidence: String? = null,
    val candidate: String? = null,
    val revision: String? = null,
    val nodes: List<String> = emptyList(),
) {
    val refs: List<String>
        get() = listOfNotNull(
            planItem,
            graph?.let { GraphPrefix + it },
            task?.let { id -> TaskPrefix + id + attempt?.let { "#$it" }.orEmpty() },
            run?.let { BoardRefs.Hangar + it },
            evidence?.let { EvidencePrefix + it },
            candidate?.let { CandidatePrefix + it },
            revision?.let { RevisionPrefix + it },
        )

    val address: String get() = refs.joinToString(" ")

    fun join(other: WorkSubject): WorkSubject = WorkSubject(
        planItem = agree("plan item", planItem, other.planItem),
        graph = agree("task graph", graph, other.graph),
        task = agree("task", task, other.task),
        attempt = agree("attempt", attempt, other.attempt),
        run = agree("run", run, other.run),
        evidence = agree("evidence", evidence, other.evidence),
        candidate = agree("candidate", candidate, other.candidate),
        revision = agree("revision", revision, other.revision),
        nodes = agree("graph nodes", nodes.ifEmpty { null }, other.nodes.ifEmpty { null }).orEmpty(),
    )

    fun covers(other: WorkSubject): Boolean = runCatching { join(other) == this }.getOrDefault(false)

    companion object {
        const val PlanPrefix = "plan:"
        const val GraphPrefix = "taskgraph:"
        const val TaskPrefix = "task:"
        const val EvidencePrefix = "evidence:"
        const val CandidatePrefix = "candidate:"
        const val RevisionPrefix = "source:"

        fun evidenceKey(task: AgentTaskTarget?, thread: String): String = task?.evidenceTask ?: thread

        fun of(refs: Iterable<String>): WorkSubject =
            refs.fold(WorkSubject()) { subject, ref -> subject.join(facet(ref)) }

        fun parse(address: String): WorkSubject = of(address.split(' ').filter(String::isNotEmpty))

        fun of(task: BoardTask, evidence: AgentTaskEvidence?): WorkSubject {
            val plan = requireNotNull(task.graph) { "Task ${task.id} belongs to no task graph" }
            val candidate = plan.outcome?.takeIf { it.attempt == null || it.attempt == plan.attempt }?.candidateId
            val captured = evidence?.takeIf { it.taskId == task.id }?.candidates?.firstOrNull { it.id == candidate }
            return WorkSubject(
                graph = plan.id,
                task = task.id,
                attempt = plan.attempt,
                run = plan.runId,
                evidence = task.id,
                candidate = candidate,
                revision = captured?.sourceDigest,
                nodes = captured?.subjects?.map { it.ref }.orEmpty(),
            )
        }

        private fun facet(ref: String): WorkSubject = when {
            ref.startsWith(PlanPrefix) -> plan(ref.body(PlanPrefix))
            ref.startsWith(GraphPrefix) -> WorkSubject(graph = ref.body(GraphPrefix))
            ref.startsWith(TaskPrefix) -> task(ref.body(TaskPrefix))
            ref.startsWith(BoardRefs.Hangar) -> WorkSubject(run = ref.body(BoardRefs.Hangar))
            ref.startsWith(EvidencePrefix) -> WorkSubject(evidence = ref.body(EvidencePrefix))
            ref.startsWith(CandidatePrefix) -> WorkSubject(candidate = ref.body(CandidatePrefix))
            ref.startsWith(RevisionPrefix) -> WorkSubject(revision = ref.body(RevisionPrefix))
            else -> throw IllegalArgumentException("Not a work subject reference: $ref")
        }

        private fun task(body: String): WorkSubject {
            val attempt = body.substringAfterLast('#', "")
            if (attempt.isEmpty()) return WorkSubject(task = body)
            val number = attempt.toIntOrNull()?.takeIf { it >= 0 }
            requireNotNull(number) { "A task attempt is a number: $body" }
            return WorkSubject(task = body.substringBeforeLast('#').also(::requireBody), attempt = number)
        }

        private fun plan(body: String): WorkSubject {
            require(body.substringBefore('#').isNotEmpty() && body.substringAfter('#', "").isNotEmpty()) {
                "A plan item reference is plan:<thread>#<item>"
            }
            return WorkSubject(planItem = PlanPrefix + body)
        }
    }
}

private fun String.body(prefix: String): String = removePrefix(prefix).also(::requireBody)

private fun requireBody(body: String) {
    require(body.isNotEmpty() && body.length <= MaxBody && body.none { it.isWhitespace() || it.isISOControl() }) {
        "A subject reference needs a single-line value of at most $MaxBody characters"
    }
}

private fun <T : Any> agree(facet: String, mine: T?, theirs: T?): T? {
    require(mine == null || theirs == null || mine == theirs) { "The subject is bound to $facet $mine, not $theirs" }
    return mine ?: theirs
}

private const val MaxBody = 512
