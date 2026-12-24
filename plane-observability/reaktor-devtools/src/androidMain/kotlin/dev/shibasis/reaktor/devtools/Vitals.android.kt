package dev.shibasis.reaktor.devtools

import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Choreographer
import android.view.FrameMetrics
import android.view.Window
import java.io.File

/**
 * Frame timing from the platform's own vsync callback with zero heap allocation per frame.
 *
 * Uses a fixed 31-slot ring and scratch insertion sort so the median refresh interval is computed
 * strictly in place on the main thread with zero boxed collections or `List.sorted()` allocations.
 */
private object AndroidFrameVitals : FrameVitalsSource {
    private const val WindowSize = 31

    override fun start(onFrame: (frameNanos: Long, intervalNanos: Long) -> Unit): Cancellable {
        var previous = 0L
        var running = true
        val main = Handler(Looper.getMainLooper())
        var installed: Choreographer? = null
        lateinit var callback: Choreographer.FrameCallback
        val ring = LongArray(WindowSize)
        val scratch = LongArray(WindowSize)
        var filled = 0
        var cursor = 0
        callback = Choreographer.FrameCallback { frameTimeNanos ->
            if (!running) return@FrameCallback
            if (previous != 0L) {
                val interval = frameTimeNanos - previous
                val expected = if (filled == 0) interval else medianInPlace(ring, scratch, filled)
                onFrame(interval, expected)
                ring[cursor] = interval
                cursor = (cursor + 1) % WindowSize
                if (filled < WindowSize) filled++
            }
            previous = frameTimeNanos
            installed?.postFrameCallback(callback)
        }
        main.post {
            if (!running) return@post
            installed = Choreographer.getInstance().also { it.postFrameCallback(callback) }
        }
        return Cancellable {
            running = false
            main.post { installed?.removeFrameCallback(callback) }
        }
    }
}

/**
 * Off-main-thread frame metrics using Android's [Window.OnFrameMetricsAvailableListener] (API 24+).
 *
 * Measures total GPU + UI frame duration on a dedicated background [HandlerThread], avoiding main
 * thread contention and capturing RenderThread stalls that `Choreographer` alone cannot see.
 */
class AndroidWindowFrameVitals(private val window: Window) : FrameVitalsSource {
    override fun start(onFrame: (frameNanos: Long, intervalNanos: Long) -> Unit): Cancellable? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        val thread = HandlerThread("reaktor-frame-metrics").apply { start() }
        val handler = Handler(thread.looper)
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                metrics.getMetric(FrameMetrics.DEADLINE).takeIf { it > 0L } ?: DefaultFrameNanos
            } else {
                DefaultFrameNanos
            }
            if (total > 0L) onFrame(total, deadline)
        }
        window.addOnFrameMetricsAvailableListener(listener, handler)
        return Cancellable {
            runCatching { window.removeOnFrameMetricsAvailableListener(listener) }
            thread.quitSafely()
        }
    }

    private companion object {
        const val DefaultFrameNanos = 16_666_667L
    }
}

private fun medianInPlace(ring: LongArray, scratch: LongArray, size: Int): Long {
    for (i in 0 until size) {
        val value = ring[i]
        var j = i - 1
        while (j >= 0 && scratch[j] > value) {
            scratch[j + 1] = scratch[j]
            j--
        }
        scratch[j + 1] = value
    }
    return scratch[size / 2]
}

/**
 * Lightweight memory readings without `Debug.getMemoryInfo()` Binder/smaps IPC stalls on the hot
 * polling loop. Native allocations are tracked via `Debug.getNativeHeapAllocatedSize()`.
 */
private object AndroidMemoryVitals : MemoryVitalsSource {
    override fun read(): MemoryReading {
        val runtime = Runtime.getRuntime()
        return MemoryReading(
            usedBytes = runtime.totalMemory() - runtime.freeMemory(),
            totalBytes = runtime.maxMemory(),
            nativeBytes = Debug.getNativeHeapAllocatedSize(),
        )
    }
}

actual fun frameVitalsSource(): FrameVitalsSource = AndroidFrameVitals

actual fun memoryVitalsSource(): MemoryVitalsSource = AndroidMemoryVitals

/**
 * Reports are written under `java.io.tmpdir`, which Android points at the app's own cache
 * directory. That avoids threading a `Context` through the agent's construction for the one
 * feature that needs a filesystem.
 */
actual fun crashStore(applicationId: String): CrashStore = FileCrashStore(
    File(System.getProperty("java.io.tmpdir") ?: ".", "reaktor-devtools/$applicationId"),
)

actual fun installCrashHandler(agent: DevToolsAgent, store: CrashStore): Cancellable? {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    val handler = Thread.UncaughtExceptionHandler { thread, throwable ->
        runCatching {
            store.write(
                buildCrashReport(
                    kind = throwable::class.qualifiedName ?: "Throwable",
                    message = throwable.message.orEmpty(),
                    stack = throwable.stackTraceToString(),
                    threadName = thread.name,
                    epochMillis = System.currentTimeMillis(),
                    context = agent.crashContext(),
                )
            )
        }
        // Chained, never replaced: Crashlytics and the platform reporter are still entitled to
        // this crash, and a developer tool that swallows one is worse than no tool.
        previous?.uncaughtException(thread, throwable)
    }
    Thread.setDefaultUncaughtExceptionHandler(handler)
    return Cancellable { Thread.setDefaultUncaughtExceptionHandler(previous) }
}
