package dev.shibasis.reaktor.core.lifecycle

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.awt.desktop.AppForegroundEvent
import java.awt.desktop.AppForegroundListener
import java.awt.desktop.SystemSleepEvent
import java.awt.desktop.SystemSleepListener
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener

/**
 * JVM [AppLifecycle] supporting both headless servers (defaulting to [AppPhase.Foreground] without
 * initializing AWT) and desktop windows via opt-in [attachWindow] and [attachDesktopEvents].
 */
class JvmAppLifecycle(
    initialPhase: AppPhase = AppPhase.Foreground,
) : AppLifecycle {
    private val lifecycleState = AppLifecycleState(initialPhase)
    private val hooksLock = SynchronizedObject()
    private val detachHooks = LinkedHashSet<() -> Unit>()

    override val state: StateFlow<AppPhase> = lifecycleState.state
    override val foregroundEvents: Flow<Unit> = lifecycleState.foregroundEvents

    fun transition(phase: AppPhase): Boolean = lifecycleState.transition(phase)

    fun attachWindow(window: Window): AutoCloseable {
        if (lifecycleState.isClosed) return AutoCloseable {}
        val focusListener = object : WindowFocusListener {
            override fun windowGainedFocus(event: WindowEvent?) {
                lifecycleState.transition(AppPhase.Foreground)
            }

            override fun windowLostFocus(event: WindowEvent?) {
                lifecycleState.transition(AppPhase.Inactive)
            }
        }
        val stateListener = object : WindowAdapter() {
            override fun windowIconified(event: WindowEvent?) {
                lifecycleState.transition(AppPhase.Background)
            }

            override fun windowDeiconified(event: WindowEvent?) {
                lifecycleState.transition(AppPhase.Foreground)
            }
        }
        window.addWindowFocusListener(focusListener)
        window.addWindowListener(stateListener)
        return registerDetachHook {
            window.removeWindowFocusListener(focusListener)
            window.removeWindowListener(stateListener)
        }
    }

    fun attachDesktopEvents(): AutoCloseable {
        if (lifecycleState.isClosed || GraphicsEnvironment.isHeadless() || !Desktop.isDesktopSupported()) {
            return AutoCloseable {}
        }
        val desktop = runCatching { Desktop.getDesktop() }.getOrNull() ?: return AutoCloseable {}
        val removals = mutableListOf<() -> Unit>()
        attachForegroundListener(desktop)?.let(removals::add)
        attachSleepListener(desktop)?.let(removals::add)
        if (removals.isEmpty()) return AutoCloseable {}
        return registerDetachHook {
            removals.forEach(::ignoreFailure)
        }
    }

    override fun close() {
        if (!lifecycleState.markClosed()) return
        val toRun = synchronized(hooksLock) {
            val copy = detachHooks.toList()
            detachHooks.clear()
            copy
        }
        toRun.forEach(::ignoreFailure)
    }

    private fun attachForegroundListener(desktop: Desktop): (() -> Unit)? {
        if (!desktop.isSupported(Desktop.Action.APP_EVENT_FOREGROUND)) return null
        val listener = object : AppForegroundListener {
            override fun appRaisedToForeground(event: AppForegroundEvent?) {
                lifecycleState.transition(AppPhase.Foreground)
            }

            override fun appMovedToBackground(event: AppForegroundEvent?) {
                lifecycleState.transition(AppPhase.Background)
            }
        }
        return runCatching {
            desktop.addAppEventListener(listener)
            val remove: () -> Unit = { desktop.removeAppEventListener(listener) }
            remove
        }.getOrNull()
    }

    private fun attachSleepListener(desktop: Desktop): (() -> Unit)? {
        if (!desktop.isSupported(Desktop.Action.APP_EVENT_SYSTEM_SLEEP)) return null
        val listener = object : SystemSleepListener {
            override fun systemAboutToSleep(event: SystemSleepEvent?) {
                lifecycleState.transition(AppPhase.Background)
            }

            override fun systemAwoke(event: SystemSleepEvent?) {
                lifecycleState.transition(AppPhase.Foreground)
            }
        }
        return runCatching {
            desktop.addAppEventListener(listener)
            val remove: () -> Unit = { desktop.removeAppEventListener(listener) }
            remove
        }.getOrNull()
    }

    private fun registerDetachHook(detach: () -> Unit): AutoCloseable {
        var detached = false
        lateinit var hook: () -> Unit
        hook = {
            val shouldRun = synchronized(hooksLock) {
                if (detached) {
                    false
                } else {
                    detached = true
                    detachHooks.remove(hook)
                    true
                }
            }
            if (shouldRun) ignoreFailure(detach)
        }
        val accepted = synchronized(hooksLock) {
            if (lifecycleState.isClosed) {
                false
            } else {
                detachHooks.add(hook)
                true
            }
        }
        if (!accepted) {
            ignoreFailure(detach)
            return AutoCloseable {}
        }
        return AutoCloseable { hook() }
    }
}

private inline fun ignoreFailure(block: () -> Unit) {
    runCatching(block).getOrNull()
}
