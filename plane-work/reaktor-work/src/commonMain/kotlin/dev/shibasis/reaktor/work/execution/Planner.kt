package dev.shibasis.reaktor.work.execution

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.graph.step.EitherNode
import dev.shibasis.reaktor.graph.step.InputNode
import dev.shibasis.reaktor.graph.step.Outcomes
import dev.shibasis.reaktor.graph.step.Output
import dev.shibasis.reaktor.graph.step.StepNode
import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.graph.step.readiness
import dev.shibasis.reaktor.work.definition.CallNode
import dev.shibasis.reaktor.work.definition.EachNode
import dev.shibasis.reaktor.work.definition.LoopNode
import dev.shibasis.reaktor.work.definition.MaxFanOut
import dev.shibasis.reaktor.work.definition.SignalNode
import dev.shibasis.reaktor.work.definition.TimerNode
import dev.shibasis.reaktor.work.definition.WorkflowPlan
import dev.shibasis.reaktor.work.run.ChildRecord
import dev.shibasis.reaktor.work.run.ChildResults
import dev.shibasis.reaktor.work.run.MaxPayloadBytes
import dev.shibasis.reaktor.work.run.MaxRunIdLength
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.RunState
import dev.shibasis.reaktor.work.run.StepRecord
import dev.shibasis.reaktor.work.spine.StepInput
import dev.shibasis.reaktor.work.spine.WorkSpec
import dev.shibasis.reaktor.work.spine.WorkSpine
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.jsonArray

internal class Advance(
    val record: RunRecord,
    val claimed: List<StepNode<*>> = emptyList(),
    val undoing: StepNode<*>? = null,
    val spawn: List<Pair<Output<*>, ChildRecord>> = emptyList(),
    val cancel: List<String> = emptyList(),
) {
    val claims: Int get() = claimed.size + if (undoing == null) 0 else 1
}

internal fun WorkflowPlan.advance(
    record: RunRecord,
    nowMillis: Long,
    owner: String,
    capacity: Int,
    outputs: Map<String, String> = emptyMap(),
): Advance =
    if (record.state.finished || record.state == RunState.Quarantined) Advance(record)
    else Pass(this, record, nowMillis, owner, capacity, outputs).advance()

private class Pass(
    private val plan: WorkflowPlan,
    private val before: RunRecord,
    private val now: Long,
    private val owner: String,
    private var capacity: Int,
    private val outputs: Map<String, String>,
) : Outcomes {
    private val steps = before.steps.toMutableMap()
    private val claimed = mutableListOf<StepNode<*>>()
    private var undoing: StepNode<*>? = null
    private val spawn = mutableListOf<Pair<Output<*>, ChildRecord>>()
    private val cancel = mutableListOf<String>()
    private var wake: Long? = null
    private var deferred = false

    override fun state(node: Output<*>): StepState = step(node).state

    override fun <T : Any> value(node: Output<T>): T? =
        result(node)?.let { json.decodeFromString(node.serializer, it) }

    private fun result(node: Output<*>): String? =
        step(node).let { it.result ?: it.childResults?.let { ref -> outputs[ref.path] } }

    fun advance(): Advance {
        expire()
        val failure = plan.nodes.firstOrNull { state(it) in Failing && it.name !in plan.handled }
        val stopping = before.cancelRequested || failure != null || before.state == RunState.Compensating
        val state = if (stopping) compensate() else forward()
        if (state.finished && before.parent != null && !before.parentNotified) wakeAt(now)
        val after = before.copy(
            steps = steps.toMap(), state = state, nextWakeAtMillis = wake, reason = reason(state, failure),
        )
        return Advance(after, claimed, undoing, spawn, cancel)
    }

    private fun forward(): RunState {
        for (node in plan.nodes) {
            evaluate(node)
            if (state(node) in Failing && node.name !in plan.handled) {
                if (claimed.isEmpty() && spawn.isEmpty()) return compensate()
                wakeAt(now)
                return RunState.Compensating
            }
        }
        val states = plan.nodes.map(::state)
        return when {
            states.all { it.settled } ->
                if (state(plan.workflow.output) == StepState.Succeeded) RunState.Succeeded else compensate()
            claimed.isNotEmpty() || deferred || StepState.Running in states -> RunState.Running
            StepState.Unknown in states -> RunState.Blocked
            else -> RunState.Waiting
        }
    }

    private fun evaluate(node: Output<*>) {
        val step = step(node)
        try {
            when (step.state) {
                StepState.Running -> if (node is StepNode<*>) {
                    step.leaseUntilMillis?.let(::wakeAt)
                } else {
                    settle(node, step)
                }
                StepState.Waiting -> open(node, step)
                StepState.Pending -> when (node.readiness(this)) {
                    null -> Unit
                    false -> put(node, step.copy(state = StepState.Skipped, dueAtMillis = null, endedAtMillis = now))
                    true -> open(node, step)
                }
                else -> Unit
            }
        } catch (failure: Throwable) {
            put(node, step.copy(
                state = StepState.Failed, endedAtMillis = now,
                reason = "Node '${node.name}' could not be evaluated: ${failure.message}",
            ))
        }
    }

    private fun open(node: Output<*>, step: StepRecord) {
        when (node) {
            is InputNode<*> -> put(node, step.copy(state = StepState.Succeeded, result = before.input,
                startedAtMillis = before.createdAtMillis, endedAtMillis = before.createdAtMillis))
            is StepNode<*> -> claim(node, step)
            is SignalNode<*> -> signal(node, step)
            is TimerNode -> timer(node, step)
            is EitherNode<*> -> {
                val selected = step(node.options.first { state(it) == StepState.Succeeded })
                put(node, step.copy(
                    state = StepState.Succeeded, startedAtMillis = now, endedAtMillis = now,
                    result = selected.result, childResults = selected.childResults,
                ))
            }
            is CallNode<*, *>, is EachNode<*, *>, is LoopNode<*, *> -> children(node, step)
        }
    }

    private fun claim(node: StepNode<*>, step: StepRecord) {
        val due = step.dueAtMillis
        when {
            due != null && due > now -> wakeAt(due)
            capacity == 0 -> {
                deferred = true
                wakeAt(now)
            }
            else -> {
                capacity--
                val lease = now.deadline(node.leaseMillis)
                put(node, step.copy(state = StepState.Running, attempt = step.attempt + 1, fence = step.fence + 1,
                    leaseOwner = owner, leaseUntilMillis = lease,
                    leaseDeadlineMillis = now.deadline(node.attemptMillis),
                    dueAtMillis = null, startedAtMillis = step.startedAtMillis ?: now))
                claimed += node
                wakeAt(lease)
            }
        }
    }

    private fun signal(node: SignalNode<*>, step: StepRecord) {
        val waiting = if (step.state == StepState.Pending) step.copy(state = StepState.Waiting, startedAtMillis = now,
            dueAtMillis = node.timeout?.let { now.deadline(it.inWholeMilliseconds) }) else step
        val delivered = before.signals[node.name]
        val due = waiting.dueAtMillis
        when {
            delivered != null -> put(node, waiting.copy(
                state = StepState.Succeeded, result = delivered, dueAtMillis = null, endedAtMillis = now,
            ))
            due != null && due <= now -> put(node, waiting.copy(
                state = StepState.TimedOut, dueAtMillis = null, endedAtMillis = now,
                reason = "No signal arrived before the timeout"))
            else -> {
                put(node, waiting)
                due?.let(::wakeAt)
            }
        }
    }

    private fun timer(node: TimerNode, step: StepRecord) {
        val waiting = if (step.state == StepState.Pending) step.copy(state = StepState.Waiting, startedAtMillis = now,
            dueAtMillis = now.deadline(node.after.inWholeMilliseconds)) else step
        val due = waiting.dueAtMillis ?: now
        if (due <= now) {
            put(node, waiting.copy(
                state = StepState.Succeeded, result = UnitResult, dueAtMillis = null, endedAtMillis = now,
            ))
        } else {
            put(node, waiting)
            wakeAt(due)
        }
    }

    private fun children(node: Output<*>, step: StepRecord) {
        val source = checkNotNull(result(node.inputs.single())) { "Missing input for '${node.name}'" }
        require(node is EachNode<*, *> || source.encodeToByteArray().size <= MaxPayloadBytes)
        val children = when (node) {
            is CallNode<*, *> -> listOf(ChildRecord(childId(node, ""), source))
            is LoopNode<*, *> -> listOf(ChildRecord(childId(node, "#0"), source))
            is EachNode<*, *> -> json.parseToJsonElement(source).jsonArray
                .also { require(it.size <= MaxFanOut) { "Each '${node.name}' exceeds $MaxFanOut items" } }
                .mapIndexed { index, item -> ChildRecord(childId(node, "/$index"), item.toString()) }
            else -> error("Node '${node.name}' runs no child workflows")
        }
        require(children.all { it.input.encodeToByteArray().size <= MaxPayloadBytes })
        settle(node, step.copy(state = StepState.Running, startedAtMillis = now, children = children))
    }

    private fun settle(node: Output<*>, step: StepRecord) {
        val unadmitted = step.children.filter { !it.admitted && it.state == null }
        if (unadmitted.isNotEmpty()) {
            spawn += unadmitted.map { node to it }
            wakeAt(now)
        }
        if (step.children.any { it.state?.finished != true }) return put(node, step)
        val ended = step.children.firstOrNull { it.state != RunState.Succeeded }
        when {
            ended != null -> put(node, step.copy(state = StepState.Failed, endedAtMillis = now,
                reason = "Child run '${ended.id}' ended ${ended.state?.name?.lowercase()}"))
            node is LoopNode<*, *> -> loop(node, step)
            else -> completeChildren(node, step)
        }
    }

    private fun completeChildren(node: Output<*>, step: StepRecord) {
        put(node, step.copy(
            state = StepState.Succeeded, result = if (step.children.isEmpty()) "[]" else null,
            childResults = if (step.children.isEmpty()) null else ChildResults(node.name, node is EachNode<*, *>),
            endedAtMillis = now,
        ))
    }

    private fun loop(node: LoopNode<*, *>, step: StepRecord) {
        val last = step.children.last()
        val following = node.following(checkNotNull(outputs[node.name] ?: last.result))
        when {
            following == null -> completeChildren(node, step)
            step.children.size >= node.limit -> put(node, step.copy(state = StepState.Failed, endedAtMillis = now,
                reason = "Loop '${node.name}' reached its limit of ${node.limit} iterations"))
            else -> {
                require(following.encodeToByteArray().size <= MaxPayloadBytes)
                val child = ChildRecord(childId(node, "#${step.children.size}"), following)
                put(node, step.copy(children = step.children + child))
                spawn += node to child
                wakeAt(now)
            }
        }
    }

    private fun compensate(): RunState {
        plan.nodes.forEach(::cancelForward)
        if (plan.nodes.any { state(it) in InFlight }) return RunState.Compensating
        if (steps.values.any { step -> step.children.any { it.state == RunState.Compensating } }) {
            return RunState.Compensating
        }
        if (plan.nodes.any { state(it) == StepState.Unknown }) return RunState.Blocked
        val next = reverseUndo(plan, ::step)
            ?: return if (before.cancelRequested) RunState.Cancelled else RunState.Failed
        if (next !is StepNode<*>) {
            cancel += step(next).children.last { it.state == RunState.Succeeded }.id
            wakeAt(now)
            return RunState.Compensating
        }
        val step = step(next)
        val due = step.dueAtMillis
        when {
            due != null && due > now -> wakeAt(due)
            capacity == 0 -> wakeAt(now)
            else -> {
                capacity--
                val lease = now.deadline(next.leaseMillis)
                put(
                    next,
                    step.copy(
                        state = StepState.Undoing,
                        undoAttempt = step.undoAttempt + 1,
                        fence = step.fence + 1,
                        leaseOwner = owner,
                        leaseUntilMillis = lease,
                        leaseDeadlineMillis = now.deadline(next.attemptMillis),
                        dueAtMillis = null,
                    ),
                )
                undoing = next
                wakeAt(lease)
            }
        }
        return RunState.Compensating
    }

    private fun cancelForward(node: Output<*>) {
        val step = step(node)
        when (step.state) {
            StepState.Pending, StepState.Waiting ->
                put(node, step.copy(state = StepState.Cancelled, dueAtMillis = null, endedAtMillis = now))

            StepState.Running -> if (node is StepNode<*>) {
                step.leaseUntilMillis?.let(::wakeAt)
            } else {
                stopChildren(node, step)
            }

            StepState.Undoing -> step.leaseUntilMillis?.let(::wakeAt)

            StepState.Succeeded -> if (step.children.isNotEmpty() && step.children.all {
                    it.state == RunState.Cancelled
                }
            ) {
                put(node, step.copy(state = StepState.Undone, childResults = null, result = null))
            }

            else -> Unit
        }
    }

    private fun stopChildren(node: Output<*>, step: StepRecord) {
        val open = step.children.filter { it.state?.finished != true }
        if (open.isEmpty()) {
            put(node, step.copy(state = StepState.Cancelled, endedAtMillis = now))
            return
        }
        for (child in open) {
            if (child.state == RunState.Compensating) continue
            if (child.admitted) cancel += child.id else spawn += node to child
            wakeAt(now)
        }
    }

    private fun expire() {
        for (node in plan.nodes) {
            if (node !is StepNode<*>) continue
            val step = step(node)
            val lease = step.leaseUntilMillis ?: continue
            if (lease > now) continue
            when (step.state) {
                StepState.Running -> put(node, node.interrupted(step, now, "The attempt's lease expired"))
                StepState.Undoing -> put(node, undoInterrupted(step, now, "The undo's lease expired"))
                else -> Unit
            }
        }
    }

    private fun reason(state: RunState, failure: Output<*>?): String? = when (state) {
        RunState.Cancelled -> "Cancelled"
        RunState.Failed, RunState.Compensating -> when {
            failure != null -> {
                val outcome = if (state(failure) == StepState.TimedOut) "timed out" else "failed"
                "Step '${failure.name}' $outcome: ${step(failure).reason.orEmpty()}"
            }
            before.cancelRequested -> "Cancelling"
            else -> "The output '${plan.workflow.output.name}' was ${state(plan.workflow.output).name.lowercase()}"
        }
        RunState.Blocked -> plan.nodes.firstOrNull { state(it) == StepState.Unknown }
            ?.let { "Step '${it.name}' needs attention: ${step(it).reason.orEmpty()}" }
        else -> null
    }

    private fun childId(node: Output<*>, suffix: String): String {
        val epoch = step(node).effectEpoch
        val generation = if (epoch == 0L) "" else "#retry$epoch"
        val id = "${before.id}/${node.name}$generation$suffix"
        require(id.length <= MaxRunIdLength) { "Child runs nest too deep under '${before.id}'" }
        return id
    }

    private fun step(node: Output<*>): StepRecord = steps[node.name] ?: StepRecord()

    private fun put(node: Output<*>, record: StepRecord) {
        if (step(node) != record) steps[node.name] = record
    }

    private fun wakeAt(at: Long) {
        wake = minOf(wake ?: at, at)
    }
}

private fun reverseUndo(plan: WorkflowPlan, step: (Output<*>) -> StepRecord): Output<*>? {
    val candidates = plan.nodes.filter { node ->
        val row = step(node)
        (node is StepNode<*> && node.undo != null && row.state == StepState.Succeeded) ||
            row.children.any { it.state == RunState.Succeeded }
    }
    val inputs = candidates.map {
        StepInput(StepState.Succeeded, flags = WorkSpec.STEP_FLAG_HAS_UNDO, endedAtMs = step(it).endedAtMillis)
    }
    return candidates.getOrNull(WorkSpine.select().reverseUndo(inputs))
}

private val InFlight = setOf(StepState.Running, StepState.Undoing)
private val Failing = setOf(StepState.Failed, StepState.TimedOut)
private val UnitResult = json.encodeToString(Unit.serializer(), Unit)
