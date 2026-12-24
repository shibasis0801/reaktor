package dev.shibasis.reaktor.work.spine

import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.work.run.RunState
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.nio.file.Files
import java.nio.file.Path

internal class NativeWorkSpine(symbols: SymbolLookup) : WorkSpine {
    override val backend: WorkKernelBackend = WorkKernelBackend.NativeCpp

    private val abiVersionFn = symbols.bind("rwork_abi_version", JAVA_INT)
    private val specFingerprintFn = symbols.bind("rwork_spec_fingerprint", JAVA_LONG)
    private val backoffFn = symbols.bind("rwork_backoff_ms", JAVA_LONG, JAVA_INT)
    private val reduceFn = symbols.bind("rwork_reduce", JAVA_INT, ADDRESS, ADDRESS)
    private val undoFn = symbols.bind("rwork_reverse_undo", JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS)
    private val adoptFn = symbols.bind("rwork_resolve_adoption", JAVA_INT, ADDRESS, ADDRESS)
    private val cursorFn = symbols.bind("rwork_cursor_phase", JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG, ADDRESS)
    private val effectKeyFn = symbols.bind("rwork_effect_key", JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG)

    init {
        require(abiVersionFn.invokeExact() as Int == WorkSpec.ABI_VERSION) { "rwork ABI version mismatch" }
        require(specFingerprintFn.invokeExact() as Long == WorkSpec.FINGERPRINT) { "rwork spec fingerprint mismatch" }
    }

    override fun backoffMs(attempt: Int): Long = backoffFn.invokeExact(attempt) as Long

    override fun reduce(input: ReduceInput): ReduceOutput = Arena.ofConfined().use { arena ->
        val request = allocateRequest(arena, input)
        val results = allocateRecords(arena, input.steps.size, STEP_RESULT_SIZE)
        val out = arena.allocate(56L, 8L)
        out.set(ADDRESS, 40L, results)
        out.set(JAVA_LONG, 48L, input.steps.size.toLong())
        val status = reduceFn.invokeExact(request, out) as Int
        check(status == WorkSpec.OK) { "rwork_reduce failed ($status)" }
        readOutput(out, results, input.steps.size)
    }

    override fun reverseUndo(steps: List<StepInput>): Int = Arena.ofConfined().use { arena ->
        val records = allocateSteps(arena, steps)
        val out = arena.allocate(JAVA_INT)
        val status = undoFn.invokeExact(records, steps.size.toLong(), out) as Int
        check(status == WorkSpec.OK) { "rwork_reverse_undo failed ($status)" }
        out.get(JAVA_INT, 0L)
    }

    private fun allocateRequest(arena: Arena, input: ReduceInput): MemorySegment {
        val req = arena.allocate(56L, 8L)
        req.set(JAVA_INT, 0L, input.runState.ordinal)
        req.set(JAVA_INT, 4L, input.event.wireCode)
        req.set(JAVA_INT, 8L, input.eventStepIndex)
        req.set(JAVA_INT, 12L, input.flags)
        req.set(JAVA_INT, 16L, input.capacity)
        req.set(JAVA_INT, 20L, if (input.eventFence == null) 0 else 1)
        req.set(JAVA_LONG, 24L, input.nowMs)
        req.set(ADDRESS, 32L, allocateSteps(arena, input.steps))
        req.set(JAVA_LONG, 40L, input.steps.size.toLong())
        req.set(JAVA_LONG, 48L, input.eventFence ?: 0L)
        return req
    }

    private fun readOutput(out: MemorySegment, results: MemorySegment, size: Int): ReduceOutput {
        val claims = ArrayList<Int>()
        val nextSteps = List(size) { index ->
            val step = results.asSlice(index * STEP_RESULT_SIZE, STEP_RESULT_SIZE)
            if ((step.get(JAVA_INT, STEP_SIZE) and WorkSpec.CMD_CLAIM_STEP) != 0) claims += index
            readStep(step)
        }
        return ReduceOutput(
            nextRunState = RunState.entries[out.get(JAVA_INT, 0L)],
            commandsMask = out.get(JAVA_INT, 4L),
            claimedStepIndex = out.get(JAVA_INT, 8L),
            undoingStepIndex = out.get(JAVA_INT, 12L),
            nextWakeMs = if (out.get(JAVA_INT, 36L) == 0) null else out.get(JAVA_LONG, 16L),
            targetStepNextState = StepState.entries[out.get(JAVA_INT, 24L)],
            targetStepNextAttempt = out.get(JAVA_INT, 28L),
            nextRunFlags = out.get(JAVA_INT, 32L),
            nextSteps = nextSteps,
            claimedStepIndices = claims,
        )
    }

    override fun resolveAdoption(input: AdoptionInput): AdoptionKind = Arena.ofConfined().use { arena ->
        val req = arena.allocate(28L, 4L)
        req.set(JAVA_INT, 0L, if (input.workflowInstalled) 1 else 0)
        req.set(JAVA_INT, 4L, if (input.exactMatchesTarget) 1 else 0)
        req.set(JAVA_INT, 8L, if (input.exactMatchesPinned) 1 else 0)
        req.set(JAVA_INT, 12L, if (input.hasInflightStep) 1 else 0)
        req.set(JAVA_INT, 16L, if (input.migrationMatchesAndFits) 1 else 0)
        req.set(JAVA_INT, 20L, if (input.compatibleMatchesAndFits) 1 else 0)
        req.set(JAVA_INT, 24L, 0)

        val out = arena.allocate(JAVA_INT)
        val status = adoptFn.invokeExact(req, out) as Int
        check(status == WorkSpec.OK) { "rwork_resolve_adoption failed ($status)" }
        AdoptionKind.fromWireCode(out.get(JAVA_INT, 0L))
    }

    override fun cursorPhase(seenAtMs: Long, leaseMs: Long, nowMs: Long): CursorLeasePhase =
        Arena.ofConfined().use { arena ->
            require(leaseMs > 0L) { "Cursor leaseMillis must be positive" }
            val out = arena.allocate(JAVA_INT)
            val status = cursorFn.invokeExact(seenAtMs, leaseMs, nowMs, out) as Int
            check(status == WorkSpec.OK) { "rwork_cursor_phase failed ($status)" }
            CursorLeasePhase.fromWireCode(out.get(JAVA_INT, 0L))
        }

    override fun computeEffectKey(input: EffectKeyInput): String = Arena.ofConfined().use { arena ->
        val req = arena.allocate(80L, 8L)
        writeText(arena, req, 0L, input.scopeKey)
        writeText(arena, req, 16L, input.runId)
        writeText(arena, req, 32L, input.stepPath)
        input.effectPathOverride?.let { writeText(arena, req, 48L, it) }
        req.set(JAVA_LONG, 64L, input.effectEpoch)
        req.set(JAVA_INT, 72L, input.action.wireCode)
        req.set(JAVA_INT, 76L, if (input.effectPathOverride == null) 0 else 1)
        val out = arena.allocate(65L)
        val status = effectKeyFn.invokeExact(req, out, 65L) as Int
        check(status == WorkSpec.OK) { "rwork_effect_key failed ($status)" }
        out.getString(0L)
    }

    private fun writeText(arena: Arena, req: MemorySegment, offset: Long, text: String) {
        val bytes = text.encodeToByteArray()
        val segment = allocateRecords(arena, bytes.size, 1L)
        if (bytes.isNotEmpty()) segment.copyFrom(MemorySegment.ofArray(bytes))
        req.set(ADDRESS, offset, segment)
        req.set(JAVA_LONG, offset + 8L, bytes.size.toLong())
    }

    private fun allocateRecords(arena: Arena, size: Int, stride: Long): MemorySegment =
        if (size == 0) MemorySegment.NULL else arena.allocate(stride * size, 8L)

    private fun allocateSteps(arena: Arena, steps: List<StepInput>): MemorySegment {
        val records = allocateRecords(arena, steps.size, STEP_SIZE)
        steps.forEachIndexed { index, step -> writeStep(records.asSlice(index * STEP_SIZE, STEP_SIZE), step) }
        return records
    }

    private fun writeStep(record: MemorySegment, step: StepInput) {
        record.set(JAVA_INT, 0L, step.state.ordinal)
        record.set(JAVA_INT, 4L, step.attempt)
        record.set(JAVA_INT, 8L, step.undoAttempt)
        record.set(JAVA_INT, 12L, step.flags)
        record.set(JAVA_LONG, 16L, step.fence)
        record.set(JAVA_LONG, 24L, step.leaseUntilMs ?: 0L)
        record.set(JAVA_LONG, 32L, step.dueAtMs ?: 0L)
        record.set(JAVA_LONG, 40L, step.endedAtMs ?: 0L)
        record.set(JAVA_LONG, 48L, step.leaseDurationMs)
        val times = (if (step.leaseUntilMs == null) 0 else 1) or
            (if (step.dueAtMs == null) 0 else 2) or (if (step.endedAtMs == null) 0 else 4)
        record.set(JAVA_INT, 56L, times)
    }

    private fun readStep(record: MemorySegment): StepInput {
        val times = record.get(JAVA_INT, 56L)
        fun at(bit: Int, offset: Long): Long? = if ((times and bit) == 0) null else record.get(JAVA_LONG, offset)
        return StepInput(
            state = StepState.entries[record.get(JAVA_INT, 0L)],
            attempt = record.get(JAVA_INT, 4L),
            undoAttempt = record.get(JAVA_INT, 8L),
            flags = record.get(JAVA_INT, 12L),
            fence = record.get(JAVA_LONG, 16L),
            leaseUntilMs = at(1, 24L),
            dueAtMs = at(2, 32L),
            endedAtMs = at(4, 40L),
            leaseDurationMs = record.get(JAVA_LONG, 48L),
        )
    }

    companion object {
        private const val STEP_SIZE = 64L
        private const val STEP_RESULT_SIZE = 72L

        fun load(explicitPath: Path? = null): WorkSpine {
            require(ADDRESS.byteSize() == 8L) { "libreaktor_work requires a 64-bit JVM" }
            val resolved = explicitPath ?: resolveLibraryPath()
            val symbols = if (resolved == null) {
                System.loadLibrary("reaktor_work")
                SymbolLookup.loaderLookup()
            } else {
                SymbolLookup.libraryLookup(resolved, Arena.global())
            }
            return NativeWorkSpine(symbols)
        }

        private fun resolveLibraryPath(): Path? {
            val prop = System.getProperty("reaktor.work.library")?.takeIf(String::isNotBlank)
                ?: System.getenv("REAKTOR_WORK_LIBRARY")?.takeIf(String::isNotBlank)
            if (prop != null) return Path.of(prop)
            val ext = if (System.getProperty("os.name").orEmpty().lowercase().contains("mac")) "dylib" else "so"
            val local = Path.of("build/native/libreaktor_work.$ext")
            return local.takeIf(Files::isRegularFile)
        }

        private fun SymbolLookup.bind(name: String, result: MemoryLayout, vararg params: MemoryLayout) =
            Linker.nativeLinker().downcallHandle(
                find(name).orElseThrow { IllegalArgumentException("libreaktor_work is missing $name") },
                FunctionDescriptor.of(result, *params),
            )
    }
}
