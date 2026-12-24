package dev.shibasis.reaktor.work.graph.runtime

import kotlinx.coroutines.CompletableDeferred

internal expect fun CompletableDeferred<Unit>.awaitIrrevocableTurn()
