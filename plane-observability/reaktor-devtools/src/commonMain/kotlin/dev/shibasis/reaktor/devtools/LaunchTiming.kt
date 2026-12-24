package dev.shibasis.reaktor.devtools

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update

internal expect fun millisSinceProcessStart(): Double?

/**
 * Process launch waterfall & Time-To-Full-Display (TTFD) tracker.
 *
 * Records cold/warm/hot classification plus structured milestones (`AppInit`, `GraphReady`,
 * `FirstFrame`, `FirstData`, `FullyDrawn`) so the workbench can break down startup latency.
 */
object LaunchTiming {
    const val MilestoneAppInit = "AppInit"
    const val MilestoneGraphReady = "GraphReady"
    const val MilestoneFirstFrame = "FirstFrame"
    const val MilestoneFirstData = "FirstData"
    const val MilestoneFullyDrawn = "FullyDrawn"

    private val reportedFirstFrame = atomic(false)
    private val launchKind = atomic("cold")
    private val firstFrameMs = atomic<Double?>(null)
    private val milestones = atomic<Map<String, Double>>(emptyMap())

    fun markMilestone(agent: DevToolsAgent? = null, name: String, elapsedMillis: Double? = millisSinceProcessStart()) {
        val ms = elapsedMillis?.takeIf { it in 0.0..ColdLaunchLimitMillis } ?: return
        milestones.update { current ->
            if (name in current) current else current + (name to ms)
        }
        if (agent != null && (name == MilestoneFullyDrawn || name == MilestoneFirstData)) {
            emitSnapshot(agent)
        }
    }

    fun markLaunchKind(kind: String) {
        if (kind in setOf("cold", "warm", "hot")) launchKind.value = kind
    }

    fun firstFrame(agent: DevToolsAgent, kind: String? = null) {
        if (!reportedFirstFrame.compareAndSet(expect = false, update = true)) return
        kind?.let(::markLaunchKind)
        val millis = millisSinceProcessStart()?.takeIf { it in 0.0..ColdLaunchLimitMillis } ?: return
        firstFrameMs.value = millis
        milestones.update { it + (MilestoneFirstFrame to millis) }
        emitSnapshot(agent)
    }

    fun reportFullyDrawn(agent: DevToolsAgent) {
        markMilestone(agent, MilestoneFullyDrawn)
    }

    internal fun resetForTest() {
        reportedFirstFrame.value = false
        launchKind.value = "cold"
        firstFrameMs.value = null
        milestones.value = emptyMap()
    }

    private fun emitSnapshot(agent: DevToolsAgent) {
        val ff = firstFrameMs.value ?: milestones.value[MilestoneFirstFrame] ?: millisSinceProcessStart() ?: return
        val snap = milestones.value
        val kind = launchKind.value
        agent.startup.emit { sequence, nanos ->
            AgentFact.Startup(
                sequence = sequence,
                monotonicNanos = nanos,
                firstFrameMillis = ff,
                kind = kind,
                milestones = snap,
            )
        }
    }
}

private const val ColdLaunchLimitMillis = 60_000.0
