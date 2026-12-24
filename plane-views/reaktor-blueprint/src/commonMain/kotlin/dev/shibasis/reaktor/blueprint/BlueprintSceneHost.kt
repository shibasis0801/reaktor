package dev.shibasis.reaktor.blueprint

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import dev.shibasis.reaktor.blueprint.layout.StickyRegionLayouter
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Use opaque, non-secret identities. Change security when the effective principal or permissions change. */
data class BlueprintAuthority(val tenant: String = "", val security: Any? = null)

val LocalBlueprintAuthority = staticCompositionLocalOf { BlueprintAuthority() }

/** All fields must match for a pending request to display the last committed scene. */
data class BlueprintSceneScope(
    val workspace: String,
    val authority: BlueprintAuthority,
    val source: Any,
)

data class BlueprintScene<K, S, V>(val key: K, val source: S, val value: V)

data class BlueprintPresentation<K, S, V>(
    val scene: BlueprintScene<K, S, V>?,
    val pending: Boolean,
    val failure: Throwable?,
    val layoutStarts: Long,
)

private class SceneRequest<V : Any>(val cached: V?, val previous: V?) {
    private fun incremental(value: V) = previous is BlueprintLayout<*> && value is BlueprintLayout<*> &&
        StickyRegionLayouter.compatible(previous, value)

    var result by mutableStateOf<Result<V>?>(cached?.takeUnless(::incremental)?.let { Result.success(it) })

    fun settle(value: V, checkActive: () -> Unit): V {
        if (!incremental(value) || previous !is BlueprintLayout<*> || value !is BlueprintLayout<*>) return value
        // BlueprintLayout is final. settle copies this exact value and preserves its key type.
        @Suppress("UNCHECKED_CAST")
        return StickyRegionLayouter.settle(previous, value, checkActive) as V
    }
}

/** Only an applied composition can replace the front buffer. Requests have isolated result slots. */
private class SceneBuffers<K, S, V> {
    var front: BlueprintScene<K, S, V>? = null
    var frontMode: Any? = null
    var starts = 0L
}

/**
 * A null geometry key means that measurement is pending. A changed key keeps the previous source and
 * geometry together until a successful frame-boundary commit. Fresh overlays bind immediately on a hit.
 * The scope is checked during composition, before any effect or asynchronous cache lookup can run.
 */
@Composable
fun <K : Any, S : Any, V : Any> BlueprintSceneHost(
    scope: BlueprintSceneScope,
    geometry: K?,
    source: S,
    attempt: Any? = null,
    cached: (K) -> V? = { null },
    layoutMode: Any? = null,
    layout: suspend (K) -> V,
): BlueprintPresentation<K, S, V> {
    val buffers = remember(scope) { SceneBuffers<K, S, V>() }
    val request = remember(buffers, geometry, attempt, layoutMode) {
        val previous = buffers.front
        val sameMode = buffers.frontMode == layoutMode
        val hit = previous?.takeIf { sameMode && it.key == geometry }
        SceneRequest(hit?.value ?: geometry?.let(cached), previous?.takeIf { sameMode && hit == null }?.value)
    }
    val latest by rememberUpdatedState(request)
    LaunchedEffect(request) {
        if (geometry == null || request.result != null) return@LaunchedEffect
        if (request.cached == null) buffers.starts++
        val outcome = runCatchingCancellable {
            withContext(DefaultFrameLayouter.dispatcher) {
                val candidate = request.cached ?: layout(geometry)
                val context = currentCoroutineContext()
                context.ensureActive()
                request.settle(candidate) { context.ensureActive() }
            }
        }
        currentCoroutineContext().ensureActive()
        withFrameNanos {
            if (latest === request) request.result = outcome
        }
    }
    val outcome = request.result
    val value = outcome?.getOrNull()
    val scene = if (geometry != null && value != null) BlueprintScene(geometry, source, value) else buffers.front
    SideEffect {
        buffers.front = scene
        if (geometry != null && value != null) buffers.frontMode = layoutMode
    }
    return BlueprintPresentation(scene, outcome == null, outcome?.exceptionOrNull(), buffers.starts)
}
