package dev.shibasis.reaktor.web.surface

import dev.shibasis.reaktor.web.WebSessionState

/**
 * Where an embedded page stands, read from its session the same way on every platform, so "loading",
 * "ready" and "failed" mean one thing whichever view draws the page.
 *
 * A page that has been shown once stays on screen through later navigations and failed refreshes —
 * the surface never blanks a page someone was reading. The host says what went wrong instead.
 */
sealed interface WebSurfacePhase {
    /** No session yet: the native view is being created. */
    data object Starting : WebSurfacePhase

    /** The first page has not finished loading. There is nothing real to show. */
    data object Loading : WebSurfacePhase

    /** A page is committed and finished. */
    data object Ready : WebSurfacePhase

    /** A later navigation is in flight; the page already shown stays up meanwhile. */
    data object Refreshing : WebSurfacePhase

    /** The last navigation failed after a page was shown; that page stays up and [reason] says why. */
    data class Stale(val reason: String) : WebSurfacePhase

    /** The page never loaded, or the view itself failed. [reason] is what the view reported. */
    data class Failed(val reason: String) : WebSurfacePhase

    /** Whether the native view belongs on screen in this phase. */
    val showsPage: Boolean get() = this == Ready || this == Refreshing || this is Stale
}

/**
 * The phase of a page. [presented] is whether this view has shown a page before; it is what lets a
 * failed refresh keep the established page instead of falling back to an empty surface.
 */
fun webSurfacePhase(page: WebSessionState?, failure: Throwable?, presented: Boolean): WebSurfacePhase = when {
    failure != null -> WebSurfacePhase.Failed(failure.message?.takeIf(String::isNotBlank) ?: failure::class.simpleName ?: "The embedded view failed")
    page == null -> WebSurfacePhase.Starting
    page.requestedContent != null && page.committedUrl != null && !page.loading && page.error == null && !page.closed -> WebSurfacePhase.Ready
    page.error != null -> if (presented) WebSurfacePhase.Stale(page.error) else WebSurfacePhase.Failed(page.error)
    presented -> WebSurfacePhase.Refreshing
    else -> WebSurfacePhase.Loading
}
