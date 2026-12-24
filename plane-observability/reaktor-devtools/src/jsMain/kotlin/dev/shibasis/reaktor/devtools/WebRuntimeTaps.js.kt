package dev.shibasis.reaktor.devtools

import kotlinx.browser.window
import org.w3c.dom.events.Event

/**
 * Browser-side runtime observability taps bridging `console.*`, `window.onerror`,
 * `unhandledrejection`, and `window.fetch` into both [DevToolsAgent] streams and the
 * `window.__reaktorDiagnostics` snapshot read by Hangar Studio's Web Runtime Inspector.
 *
 * All messages and URLs are bounded and PII-redacted (never capturing request/response bodies
 * or authorization headers).
 */
fun installWebRuntimeTaps(
    appId: String = "",
    environment: String = "",
    agent: DevToolsAgent? = null,
): () -> Unit {
    val win = js("typeof window !== 'undefined' ? window : null") ?: return {}
    val existing = win.__reaktorDiagnostics
    if (existing != null && existing.installed == true) {
        if (appId.isNotBlank()) existing.appId = appId
        if (environment.isNotBlank()) existing.environment = environment
        return {}
    }

    val consoleRing = js("[]")
    val networkRing = js("[]")
    val errorRing = js("[]")
    val state = js("({})")
    state.installed = true
    state.appId = appId
    state.environment = environment
    state.startupError = null
    state.console = consoleRing
    state.network = networkRing
    state.errors = errorRing

    fun pushRing(ring: dynamic, entry: dynamic, limit: Int) {
        ring.push(entry)
        while ((ring.length as Int) > limit) ring.shift()
    }

    fun recordLog(level: String, subsystem: String, rawMessage: String) {
        val message = rawMessage.take(320).redacted()
        val entry = js("({})")
        entry.at = kotlin.js.Date.now()
        entry.level = level
        entry.subsystem = subsystem
        entry.message = message
        pushRing(consoleRing, entry, MaxConsoleEntries)
        if (level == "error") pushRing(errorRing, entry, MaxErrorEntries)
        val sink = agent?.log ?: return
        when (level) {
            "error" -> sink.error(subsystem, message)
            "warn" -> sink.warn(subsystem, message)
            "info" -> sink.info(subsystem, message)
            else -> sink.debug(subsystem, message)
        }
    }

    state.recordStartupError = { title: String, detail: String, stack: String? ->
        val err = js("({})")
        err.at = kotlin.js.Date.now()
        err.title = title.take(120).redacted()
        err.detail = detail.take(400).redacted()
        err.stack = stack?.take(1200)?.redacted().orEmpty()
        state.startupError = err
        recordLog("error", "startup", "$title: $detail")
    }
    state.clear = {
        consoleRing.length = 0
        networkRing.length = 0
        errorRing.length = 0
        state.startupError = null
        true
    }
    win.__reaktorDiagnostics = state

    // Wrap console.log / info / warn / error
    val consoleObj = js("typeof console !== 'undefined' ? console : null")
    val originals = js("({})")
    val levels = arrayOf("log" to "debug", "info" to "info", "warn" to "warn", "error" to "error")
    if (consoleObj != null) {
        for ((method, level) in levels) {
            val orig = consoleObj[method]
            if (jsTypeOf(orig) == "function") {
                originals[method] = orig
                consoleObj[method] = {
                    val args = js("Array.prototype.slice.call(arguments)")
                    val formatted = formatConsoleArgs(args)
                    runCatching { recordLog(level, "console", formatted) }
                    orig.apply(consoleObj, args)
                }
            }
        }
    }

    // Global error & unhandledrejection listeners
    val onError: (Event) -> Unit = { event ->
        val dyn = event.asDynamic()
        val msg = (dyn.message as? String)
            ?: (dyn.error?.message as? String)
            ?: "Uncaught script error"
        val loc = listOfNotNull(
            (dyn.filename as? String)?.substringAfterLast('/')?.takeIf { it.isNotBlank() },
            (dyn.lineno as? Number)?.toInt()?.takeIf { it > 0 }?.let { ":$it" },
        ).joinToString("")
        recordLog("error", "window.error", if (loc.isNotBlank()) "$msg ($loc)" else msg)
    }
    val onRejection: (Event) -> Unit = { event ->
        val reason = event.asDynamic().reason
        val msg = (reason?.message as? String) ?: reason?.toString() ?: "Unhandled promise rejection"
        recordLog("error", "unhandledrejection", msg)
    }
    window.addEventListener("error", onError)
    window.addEventListener("unhandledrejection", onRejection)

    // Wrap window.fetch for sanitized Network tab visibility (no headers/bodies captured)
    val originalFetch = win.fetch
    if (jsTypeOf(originalFetch) == "function") {
        win.fetch = { input: dynamic, init: dynamic ->
            val rawUrl = when {
                input is String -> input
                input != null && input.url is String -> input.url as String
                else -> ""
            }
            val method = ((init?.method as? String) ?: (input?.method as? String) ?: "GET").uppercase()
            val sanitizedUrl = sanitizeNetworkUrl(rawUrl)
            val startedAt = kotlin.js.Date.now()
            val promise = originalFetch.call(win, input, init)
            promise.then(
                { response: dynamic ->
                    val status = (response?.status as? Number)?.toInt() ?: 0
                    val durationMs = (kotlin.js.Date.now() - startedAt).toInt().coerceAtLeast(0)
                    val entry = js("({})")
                    entry.at = startedAt
                    entry.method = method
                    entry.url = sanitizedUrl
                    entry.status = status
                    entry.ok = response?.ok == true
                    entry.durationMs = durationMs
                    entry.error = if (status >= 400) "HTTP $status" else null
                    pushRing(networkRing, entry, MaxNetworkEntries)
                    if (status >= 400) {
                        recordLog("warn", "fetch", "$method $sanitizedUrl -> HTTP $status (${durationMs}ms)")
                    }
                    response
                },
                { failure: dynamic ->
                    val durationMs = (kotlin.js.Date.now() - startedAt).toInt().coerceAtLeast(0)
                    val errMsg = ((failure?.message as? String) ?: failure?.toString() ?: "Network error").take(180).redacted()
                    val entry = js("({})")
                    entry.at = startedAt
                    entry.method = method
                    entry.url = sanitizedUrl
                    entry.status = 0
                    entry.ok = false
                    entry.durationMs = durationMs
                    entry.error = errMsg
                    pushRing(networkRing, entry, MaxNetworkEntries)
                    recordLog("error", "fetch", "$method $sanitizedUrl failed: $errMsg")
                    throw failure
                },
            )
        }
    }

    return {
        window.removeEventListener("error", onError)
        window.removeEventListener("unhandledrejection", onRejection)
        if (consoleObj != null) {
            for ((method, _) in levels) {
                val orig = originals[method]
                if (orig != null) consoleObj[method] = orig
            }
        }
        if (jsTypeOf(originalFetch) == "function") win.fetch = originalFetch
        state.installed = false
    }
}

private fun formatConsoleArgs(args: dynamic): String {
    val len = (args?.length as? Int) ?: 0
    if (len == 0) return ""
    val parts = ArrayList<String>(minOf(len, 6))
    for (i in 0 until minOf(len, 6)) {
        val v = args[i]
        val text: String = when {
            v == null -> "null"
            v is String -> v
            v is Number || v is Boolean -> v.toString()
            v.message is String -> "${v.name ?: "Error"}: ${v.message}"
            else -> runCatching { JSON.stringify(v) }.getOrNull() ?: "$v"
        }
        parts += text.take(160)
    }
    return parts.joinToString(" ")
}

private fun sanitizeNetworkUrl(raw: String): String {
    if (raw.isBlank()) return "/"
    return runCatching {
        val base = window.location.origin
        val parsed = org.w3c.dom.url.URL(raw, base)
        val sameOrigin = parsed.origin == base
        val path = parsed.pathname.ifBlank { "/" }
        if (sameOrigin) path else "${parsed.origin}$path"
    }.getOrElse { raw.substringBefore('?').substringBefore('#').take(160) }
}

private const val MaxConsoleEntries = 120
private const val MaxNetworkEntries = 80
private const val MaxErrorEntries = 40
