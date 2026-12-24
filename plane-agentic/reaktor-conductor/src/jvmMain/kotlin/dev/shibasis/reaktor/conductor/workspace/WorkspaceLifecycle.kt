package dev.shibasis.reaktor.conductor.workspace

/**
 * Owns [AgentWorkspace] lifecycle state (`closed`, `suspending`, drain lease) and enforces the
 * canonical `lock -> board` acquisition order so callers cannot invert monitors.
 */
internal class WorkspaceLifecycle(
    val lock: Any,
    private val board: Any,
    private val drainLeaseNanos: Long,
    private val monotonicNanos: () -> Long,
) {
    var closed: Boolean = false
    var suspending: Boolean = false
    private var drainRenewedAt: Long? = null

    val draining: Boolean
        get() = drainRenewedAt?.let { monotonicNanos() - it < drainLeaseNanos } ?: false

    inline fun <T> withLock(block: () -> T): T = synchronized(lock) { block() }

    inline fun <T> withLockAndBoard(block: () -> T): T = synchronized(lock) {
        synchronized(board) { block() }
    }

    fun acceptsWork(): Boolean = withLock { !closed && !draining }

    fun setDrain(enabled: Boolean) {
        drainRenewedAt = if (enabled) monotonicNanos() else null
    }
}
