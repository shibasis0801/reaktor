package dev.shibasis.reaktor.core.lifecycle

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * JS [AppLifecycle] observing browser `document` visibility and `window` page/focus events, with a
 * safe non-DOM fallback for Cloudflare Workers, Web Workers, and Node runtimes.
 */
class WebAppLifecycle(
    private val scope: dynamic = js("globalThis"),
) : AppLifecycle {
    private val doc: dynamic = readOptionalProperty(scope, "document")
    private val win: dynamic = readOptionalProperty(scope, "window")
    private val hasDocumentEvents: Boolean = hasEventTarget(doc)
    private val hasWindowEvents: Boolean = hasEventTarget(win)
    private val lifecycleState = AppLifecycleState(readInitialWebPhase(doc))

    private val onVisibilityChange: (dynamic) -> Unit = {
        lifecycleState.transition(if (isDocumentHidden(doc)) AppPhase.Background else AppPhase.Foreground)
    }
    private val onPageShow: (dynamic) -> Unit = {
        if (!isDocumentHidden(doc)) lifecycleState.transition(AppPhase.Foreground)
    }
    private val onPageHide: (dynamic) -> Unit = {
        lifecycleState.transition(AppPhase.Background)
    }
    private val onFocus: (dynamic) -> Unit = {
        if (!isDocumentHidden(doc)) lifecycleState.transition(AppPhase.Foreground)
    }
    private val onBlur: (dynamic) -> Unit = {
        if (!isDocumentHidden(doc)) lifecycleState.transition(AppPhase.Inactive)
    }

    override val state: StateFlow<AppPhase> = lifecycleState.state
    override val foregroundEvents: Flow<Unit> = lifecycleState.foregroundEvents

    init {
        if (hasDocumentEvents) {
            ignoreFailure { doc.addEventListener("visibilitychange", onVisibilityChange) }
        }
        if (hasWindowEvents) {
            ignoreFailure {
                win.addEventListener("pageshow", onPageShow)
                win.addEventListener("pagehide", onPageHide)
                win.addEventListener("focus", onFocus)
                win.addEventListener("blur", onBlur)
            }
        }
    }

    override fun close() {
        if (!lifecycleState.markClosed()) return
        if (hasDocumentEvents) {
            ignoreFailure { doc.removeEventListener("visibilitychange", onVisibilityChange) }
        }
        if (hasWindowEvents) {
            ignoreFailure {
                win.removeEventListener("pageshow", onPageShow)
                win.removeEventListener("pagehide", onPageHide)
                win.removeEventListener("focus", onFocus)
                win.removeEventListener("blur", onBlur)
            }
        }
    }
}

private inline fun ignoreFailure(block: () -> Unit) {
    runCatching(block).getOrNull()
}

private fun readOptionalProperty(target: dynamic, name: String): dynamic {
    if (target == null || target == undefined) return null
    return runCatching {
        val value = target[name]
        if (value == null || value == undefined) null else value
    }.getOrNull()
}

private fun hasEventTarget(target: dynamic): Boolean =
    target != null &&
        jsTypeOf(target.addEventListener) == "function" &&
        jsTypeOf(target.removeEventListener) == "function"

private fun isDocumentHidden(doc: dynamic): Boolean {
    if (doc == null) return false
    val visibility = runCatching { doc.visibilityState as? String }.getOrNull()
    if (visibility != null) return visibility == "hidden"
    return runCatching { doc.hidden == true }.getOrDefault(false)
}

private fun readInitialWebPhase(doc: dynamic): AppPhase {
    if (doc == null) return AppPhase.Foreground
    if (isDocumentHidden(doc)) return AppPhase.Background
    val unfocused = jsTypeOf(doc.hasFocus) == "function" &&
        runCatching { doc.hasFocus() == false }.getOrDefault(false)
    return if (unfocused) AppPhase.Inactive else AppPhase.Foreground
}
