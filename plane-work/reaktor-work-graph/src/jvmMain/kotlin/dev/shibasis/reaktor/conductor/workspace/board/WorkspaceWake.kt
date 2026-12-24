package dev.shibasis.reaktor.conductor.workspace.board

import dev.shibasis.reaktor.work.graph.WakeTimer
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

internal class WorkspaceWake(
    private val clock: () -> Long,
    private val fire: () -> Unit,
) : WakeTimer, AutoCloseable {
    private val executor = ScheduledThreadPoolExecutor(1) { work ->
        Thread(work, "WorkspaceWorkGraph-wake").apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }
    private var deadline: Long? = null
    private var scheduled: ScheduledFuture<*>? = null
    private var generation = 0L

    @Synchronized override fun arm(at: Long?) {
        if (executor.isShutdown || deadline == at) return
        val turn = ++generation
        scheduled?.cancel(false)
        deadline = at
        scheduled = if (at == null) null else executor.schedule({
            val run = synchronized(this) {
                if (turn != generation || executor.isShutdown) false
                else {
                    deadline = null
                    scheduled = null
                    true
                }
            }
            if (run) {
                try { fire() }
                catch (error: Exception) {
                    Logger.getLogger(WorkspaceWake::class.java.name).warning("Workspace timer failed: ${error.javaClass.simpleName}")
                }
            }
        }, (at - clock()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
    }

    override fun close() {
        synchronized(this) {
            executor.shutdown()
            scheduled?.cancel(false)
        }
        check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "A work graph timer is still running" }
    }
}
