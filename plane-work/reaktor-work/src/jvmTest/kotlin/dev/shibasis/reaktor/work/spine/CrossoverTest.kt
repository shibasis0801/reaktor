package dev.shibasis.reaktor.work.spine

import dev.shibasis.reaktor.graph.step.StepState
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.spine.AttestationCandidate
import dev.shibasis.reaktor.work.graph.spine.GrantAttenuationRequest
import dev.shibasis.reaktor.work.graph.spine.IntervalHold
import dev.shibasis.reaktor.work.graph.spine.V3KernelBackend
import dev.shibasis.reaktor.work.graph.spine.V3Spine
import dev.shibasis.reaktor.work.run.RunState
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.TimeSource

/** Opt-in comparison of the public calls, including JVM/FFM conversion, arena lifetime and result reads. */
class CrossoverTest {
    @Volatile
    private var consumed: Any? = null

    @Test
    fun compareLiveSelections() {
        assumeTrue(System.getenv("REAKTOR_SPINE_BENCH") == "1")
        val kotlin = V3Spine.select(V3KernelBackend.PureKotlin)
        val native = V3Spine.select(V3KernelBackend.NativeCpp)
        val work = WorkSpine.select(WorkKernelBackend.PureKotlin)
        val nativeWork = WorkSpine.select(WorkKernelBackend.NativeCpp)
        println("Auto V3=${V3Spine.select().backend} Work=${WorkSpine.select().backend}")
        compareScalarCalls(kotlin, native, work, nativeWork)
        for (size in listOf(1, 8, 64, 512, 4096)) {
            compareQueries(size, kotlin, native)
            compareSteps(size, work, nativeWork)
        }
    }

    private fun compareScalarCalls(kotlin: V3Spine, native: V3Spine, work: WorkSpine, nativeWork: WorkSpine) {
        val grant = GrantAttenuationRequest(3, 1, true, true, true, true, 100, 99)
        val adoption = AdoptionInput(true, false, false, false, true, false)
        val key = EffectKeyInput("scope", "run", "reserve", effectEpoch = 1)
        compare("validateHold", 1, kotlin, native) { it.validateHold(1, 0, 1) }
        compare("checkGrantAttenuation", 1, kotlin, native) { it.checkGrantAttenuation(grant) }
        compare("cursorPhase", 1, work, nativeWork) { it.cursorPhase(1, 100, 99) }
        compare("resolveAdoption", 1, work, nativeWork) { it.resolveAdoption(adoption) }
        compare("computeEffectKey", 1, work, nativeWork) { it.computeEffectKey(key) }
    }

    private fun compareQueries(size: Int, kotlin: V3Spine, native: V3Spine) {
        val holds = List(size) { index ->
            val start = index * 7919L % size
            IntervalHold(1, start, start + 8)
        }
        val candidates = List(size) {
            AttestationCandidate(
                it, Independence.INDEPENDENT, Independence.MECHANICAL, Truth.HOLDS, atRevision = it * 3L,
            )
        }
        compare("sweepPeakLoad", size, kotlin, native) {
            it.sweepPeakLoad(holds, 0, size + 8L, size.toLong())
        }
        compare("rankAttestations", size, kotlin, native) {
            it.rankAttestations(candidates, Independence.INDEPENDENT, true)
        }
    }

    private fun compareSteps(size: Int, kotlin: WorkSpine, native: WorkSpine) {
        val steps = List(size) { index ->
            StepInput(StepState.Succeeded, flags = WorkSpec.STEP_FLAG_HAS_UNDO, endedAtMs = index * 7L % size)
        }
        val input = ReduceInput(RunState.Running, WorkEventKind.CancelRequested, nowMs = size + 1L, steps = steps)
        compare("reverseUndo", size, kotlin, native) { it.reverseUndo(steps) }
        compare("reduce", size, kotlin, native) { it.reduce(input) }
    }

    private fun <T> compare(name: String, size: Int, kotlin: T, native: T, operation: (T) -> Any) {
        assertEquals(operation(kotlin), operation(native), "${name}(${size})")
        val calls = (64_000 / size).coerceIn(16, 30_000)
        val samples = Array(2) { LongArray(7) }
        repeat(12) { round ->
            repeat(2) { index ->
                val lane = (round + index) % 2
                val backend = if (lane == 0) kotlin else native
                val start = TimeSource.Monotonic.markNow()
                repeat(calls) { consumed = operation(backend) }
                val elapsed = start.elapsedNow().inWholeNanoseconds
                if (round >= 5) samples[lane][round - 5] = elapsed / calls
            }
        }
        val (pureNs, nativeNs) = samples.map { it.sorted()[3] }
        println("spine $name n=$size calls=$calls kotlinNs=$pureNs nativeNs=$nativeNs")
    }
}
