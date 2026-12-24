package dev.shibasis.reaktor.telemetry.vitals

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal external class PerformanceObserver(callback: (dynamic) -> Unit) {
    fun observe(options: dynamic)
    fun disconnect()
}

private val browser: Boolean get() = js("typeof document !== 'undefined' && typeof performance !== 'undefined'") as Boolean

private val supportedEntryTypes: Array<String> get() =
    js("typeof PerformanceObserver === 'undefined' ? [] : (PerformanceObserver.supportedEntryTypes || [])").unsafeCast<Array<String>>()

actual fun processUptime(): Duration? = if (browser) (js("performance.now()") as Double).milliseconds else null

private fun observe(type: String, options: dynamic, entries: (Array<dynamic>) -> Unit): () -> Unit {
    if (!browser || type !in supportedEntryTypes) return {}
    val observer = PerformanceObserver { list -> entries(list.getEntries().unsafeCast<Array<dynamic>>()) }
    options.type = type
    observer.observe(options)
    return { observer.disconnect() }
}

fun watchLongAnimationFrames(threshold: Duration, listener: (Duration) -> Unit): () -> Unit {
    val type = if ("long-animation-frame" in supportedEntryTypes) "long-animation-frame" else "longtask"
    return observe(type, js("({})")) { entries ->
        entries.forEach { entry -> (entry.duration as Double).milliseconds.takeIf { it >= threshold }?.let(listener) }
    }
}

fun watchWebVitals(listener: (String, Duration) -> Unit): () -> Unit {
    if (!browser) return {}
    val navigation: dynamic = js("performance.getEntriesByType('navigation')[0]")
    if (navigation != null && (navigation.responseStart as Double) > 0) listener("ttfb", (navigation.responseStart as Double).milliseconds)
    var largest: Double? = null
    val interactions = mutableMapOf<Int, Double>()
    var reportedInteraction = 0.0
    fun finishLargest() {
        largest?.let { listener("lcp", it.milliseconds) }
        largest = null
    }
    fun reportInteraction() {
        val inp = interactions.values.sortedDescending().getOrNull(interactions.size / 50) ?: return
        if (inp > reportedInteraction) listener("inp", inp.milliseconds)
        reportedInteraction = maxOf(reportedInteraction, inp)
    }
    val stops = listOf(
        observe("paint", js("({buffered: true})")) { entries ->
            entries.filter { it.name == "first-contentful-paint" }.forEach { listener("fcp", (it.startTime as Double).milliseconds) }
        },
        observe("largest-contentful-paint", js("({buffered: true})")) { entries ->
            val latest: dynamic = entries.lastOrNull()
            if (latest != null) largest = latest.startTime as Double
        },
        observe("event", js("({buffered: true, durationThreshold: 40})")) { entries ->
            entries.forEach { entry ->
                val id = (entry.interactionId as? Number)?.toInt() ?: 0
                if (id > 0 && (id in interactions || interactions.size < 500)) {
                    interactions[id] = maxOf(interactions[id] ?: 0.0, entry.duration as Double)
                }
            }
        },
    )
    val onInput: (dynamic) -> Unit = { finishLargest() }
    val onHidden: (dynamic) -> Unit = {
        if (js("document.visibilityState") == "hidden") { finishLargest(); reportInteraction() }
    }
    val document: dynamic = js("document")
    document.addEventListener("pointerdown", onInput, js("({once: true, capture: true})"))
    document.addEventListener("keydown", onInput, js("({once: true, capture: true})"))
    document.addEventListener("visibilitychange", onHidden, true)
    return {
        stops.forEach { it() }
        document.removeEventListener("pointerdown", onInput, true)
        document.removeEventListener("keydown", onInput, true)
        document.removeEventListener("visibilitychange", onHidden, true)
    }
}

object BrowserVitals {
    private var attached = false

    fun attach() {
        if (attached) return
        attached = true
        runCatching { watchLongAnimationFrames(AppPerformance.LongFrame) { AppPerformance.longFrame(it) } }
        runCatching { watchWebVitals { name, value -> AppPerformance.webVital(name, value) } }
    }
}
