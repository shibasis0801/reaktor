package dev.shibasis.reaktor.devtools

/**
 * Browser frame timing via `requestAnimationFrame`, heap sampling via `performance.memory`
 * (when supported by Chromium), and uncaught error/promise-rejection crash hooks.
 */
private object WebFrameVitals : FrameVitalsSource {
    override fun start(onFrame: (frameNanos: Long, intervalNanos: Long) -> Unit): Cancellable? {
        val hasRaf = js("typeof globalThis.requestAnimationFrame === 'function'") as Boolean
        if (!hasRaf) return null
        var running = true
        var lastMs = -1.0
        var handle: dynamic = null
        lateinit var tick: (Double) -> Unit
        tick = { nowMs: Double ->
            if (running) {
                if (lastMs >= 0.0) {
                    val deltaNanos = ((nowMs - lastMs) * 1_000_000.0).toLong().coerceAtLeast(0L)
                    onFrame(deltaNanos, 16_666_667L)
                }
                lastMs = nowMs
                handle = js("globalThis.requestAnimationFrame")(tick)
            }
        }
        handle = js("globalThis.requestAnimationFrame")(tick)
        return Cancellable {
            running = false
            if (handle != null && js("typeof globalThis.cancelAnimationFrame === 'function'") as Boolean) {
                js("globalThis.cancelAnimationFrame")(handle)
            }
        }
    }
}

private object WebMemoryVitals : MemoryVitalsSource {
    override fun read(): MemoryReading? {
        val mem = js("typeof performance !== 'undefined' && performance.memory ? performance.memory : null")
            ?: return null
        val used = (mem.usedJSHeapSize as? Number)?.toLong() ?: return null
        val total = (mem.jsHeapSizeLimit as? Number)?.toLong() ?: (mem.totalJSHeapSize as? Number)?.toLong() ?: used
        return MemoryReading(usedBytes = used, totalBytes = total, nativeBytes = 0L)
    }
}

actual fun frameVitalsSource(): FrameVitalsSource = WebFrameVitals

actual fun memoryVitalsSource(): MemoryVitalsSource = WebMemoryVitals

actual fun crashStore(applicationId: String): CrashStore = object : CrashStore {
    private val storageKey = "reaktor.devtools.crashes.$applicationId"
    override fun write(report: String) {
        runCatching {
            val storage = js("globalThis.sessionStorage")
            val existing = (storage.getItem(storageKey) as? String).orEmpty()
            val next = if (existing.isEmpty()) report else "$existing\u001E$report"
            storage.setItem(storageKey, next)
        }
    }
    override fun readAll(): List<String> = runCatching {
        val storage = js("globalThis.sessionStorage")
        val raw = (storage.getItem(storageKey) as? String).orEmpty()
        if (raw.isBlank()) emptyList() else raw.split('\u001E').filter(String::isNotBlank)
    }.getOrDefault(emptyList())
    override fun clear() {
        runCatching { js("globalThis.sessionStorage").removeItem(storageKey) }
    }
}

actual fun installCrashHandler(agent: DevToolsAgent, store: CrashStore): Cancellable? {
    val win = js("typeof window !== 'undefined' ? window : null") ?: return null
    val onError: (dynamic) -> Unit = { event ->
        val message = (event.message as? String).orEmpty()
        val stack = (event.error?.stack as? String) ?: "${event.filename}:${event.lineno}:${event.colno}"
        val now = kotlin.js.Date.now().toLong()
        val context = agent.crashContext()
        store.write(buildCrashReport("WindowError", message, stack, "js-main", now, context))
        agent.crashes.emit { seq, nanos ->
            AgentFact.Crash(seq, nanos, now, "WindowError", message, stack, "js-main", context)
        }
    }
    val onRejection: (dynamic) -> Unit = { event ->
        val reason = event.reason
        val message = (reason?.message as? String) ?: reason?.toString().orEmpty()
        val stack = (reason?.stack as? String).orEmpty()
        val now = kotlin.js.Date.now().toLong()
        val context = agent.crashContext()
        store.write(buildCrashReport("UnhandledRejection", message, stack, "js-main", now, context))
        agent.crashes.emit { seq, nanos ->
            AgentFact.Crash(seq, nanos, now, "UnhandledRejection", message, stack, "js-main", context)
        }
    }
    win.addEventListener("error", onError)
    win.addEventListener("unhandledrejection", onRejection)
    return Cancellable {
        win.removeEventListener("error", onError)
        win.removeEventListener("unhandledrejection", onRejection)
    }
}
