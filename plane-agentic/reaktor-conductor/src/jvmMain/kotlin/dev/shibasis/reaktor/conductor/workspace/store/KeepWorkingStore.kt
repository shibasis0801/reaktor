package dev.shibasis.reaktor.conductor.workspace.store

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardRefs
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.actor
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.digest
import dev.shibasis.reaktor.conductor.workspace.entry
import dev.shibasis.reaktor.conductor.workspace.execution.ContinuationBinding
import dev.shibasis.reaktor.conductor.workspace.execution.KeepWorkingPolicy
import dev.shibasis.reaktor.conductor.workspace.execution.KeepWorkingResult
import dev.shibasis.reaktor.conductor.workspace.execution.KeepWorkingSeat
import dev.shibasis.reaktor.conductor.workspace.plan.PlanNext
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import dev.shibasis.reaktor.conductor.workspace.session
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

class KeepWorkingStore(private val directory: Path, private val clock: () -> Long = System::currentTimeMillis) {
    private val bindings = directory.resolve("keep-working")
    private val backup = directory.resolve("keep-working.json")
    private val lock = locks.computeIfAbsent(directory.toFile().canonicalPath) { BindingChanges() }
    val changes: StateFlow<Long> = lock.revisions.asStateFlow()

    sealed interface Decision {
        val result: KeepWorkingResult
        data class Finished(override val result: KeepWorkingResult) : Decision
        data class NoWork(override val result: KeepWorkingResult) : Decision
    }

    fun read(thread: String): KeepWorkingSeat? = synchronized(lock) { load(thread)?.projected() }

    fun register(thread: String, plan: String): KeepWorkingSeat = synchronized(lock) {
        validate(thread, plan)
        load(thread)?.projected() ?: configure(thread, plan, false)
    }

    fun configure(thread: String, plan: String, paused: Boolean): KeepWorkingSeat = synchronized(lock) {
        validate(thread, plan)
        val previous = load(thread)
        val seat = KeepWorkingSeat(thread, plan, paused, (previous?.seat?.revision ?: 0) + 1, clock())
        save(ContinuationBinding(seat))
        lock.revisions.value++
        seat
    }

    fun decide(expected: KeepWorkingSeat, actor: BoardActor, plan: WorkPlan?, next: PlanNext, latestInput: String): KeepWorkingResult =
        evaluate(expected, actor, plan, next, latestInput).result

    fun evaluate(expected: KeepWorkingSeat, actor: BoardActor, plan: WorkPlan?, next: PlanNext, latestInput: String): Decision = synchronized(lock) {
        val binding = load(expected.thread)
            ?: return@synchronized Decision.Finished(KeepWorkingResult(reason = "This thread is not registered"))
        val seat = binding.projected()
        fun allow(reason: String) = Decision.Finished(KeepWorkingResult(reason = reason, seat = seat))
        if (seat.paused) return@synchronized allow("Keep working is paused")
        if (KeepWorkingPolicy.ownerStopped(latestInput)) return@synchronized allow("The owner asked to stop")
        if (seat.revision != expected.revision) return@synchronized allow("The seat changed during the plan check")
        if (actor.session != seat.thread || actor.agent == null) return@synchronized allow("The authenticated seat is unavailable")
        if (plan == null || plan.thread != seat.plan) return@synchronized allow("The plan is unavailable")
        if (next.quota != PlanNext().quota) return@synchronized allow(next.reason.ifBlank { next.quota })
        val work = KeepWorkingPolicy.work(plan, actor, next)
        if (work.isEmpty()) return@synchronized Decision.NoWork(KeepWorkingResult(reason = "No eligible work remains", seat = seat))
        val reason = KeepWorkingPolicy.reason(plan.thread, work)
        val updated = binding.take(digest(KeepWorkingPolicy.progress(plan)), reason, clock())
            ?: return@synchronized allow("No plan progress after two nudges")
        save(updated)
        Decision.Finished(KeepWorkingResult(true, reason, updated.projected()))
    }

    private fun validate(thread: String, plan: String) {
        require(BoardRefs.pattern.matches(thread) && BoardRefs.pattern.matches(plan)) { "A real thread and plan reference are required" }
    }

    private fun path(thread: String) = bindings.resolve("${digest(thread)}.json")

    private fun load(thread: String): ContinuationBinding? {
        val file = path(thread)
        if (Files.isRegularFile(file)) {
            require(Files.size(file) <= 1_000_000) { "Keep-working binding exceeds its limit" }
            return ConductorJson.decodeFromString<ContinuationBinding>(Files.readString(file)).also {
                require(it.seat.thread == thread)
            }
        }
        if (!Files.isRegularFile(backup)) return null
        require(Files.size(backup) <= 1_000_000) { "Keep-working registry exceeds its limit" }
        val old = ConductorJson.decodeFromString<PreviousRegistry>(Files.readString(backup))
        require(old.seats.size <= 4096 && old.seats.map { it.thread }.distinct().size == old.seats.size)
        return old.seats.singleOrNull { it.thread == thread }?.let { ContinuationBinding.migrate(it) }
    }

    private fun save(binding: ContinuationBinding) {
        privateDirectory(bindings)
        val file = path(binding.seat.thread)
        if (!Files.exists(file)) require(Files.list(bindings).use { it.filter { entry -> Files.isRegularFile(entry) }.limit(4096).count() } < 4096)
        atomicWrite(file, ConductorJson.encodeToString(ContinuationBinding.serializer(), binding))
    }

    @Serializable private data class PreviousRegistry(val seats: List<KeepWorkingSeat> = emptyList())

    private class BindingChanges(val revisions: MutableStateFlow<Long> = MutableStateFlow(0L))

    private companion object {
        val locks = ConcurrentHashMap<String, BindingChanges>()
    }
}
