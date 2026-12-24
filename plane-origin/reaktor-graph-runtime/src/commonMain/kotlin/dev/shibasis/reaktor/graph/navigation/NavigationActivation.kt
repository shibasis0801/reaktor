package dev.shibasis.reaktor.graph.navigation

import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.Node
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

class NavigationActivation(
    val entryId: Uuid?,
    val context: CoroutineContext,
    val started: TimeMark = TimeSource.Monotonic.markNow(),
) {
    private var presented = false

    internal fun claimPresentation(): Boolean = !presented.also { presented = true }
}

class ScreenPresentation(
    val graph: Graph,
    val node: Node,
    val route: String,
    val navigation: NavigationActivation?,
) {
    val sinceNavigation: Duration? = navigation?.started?.elapsedNow()
}
