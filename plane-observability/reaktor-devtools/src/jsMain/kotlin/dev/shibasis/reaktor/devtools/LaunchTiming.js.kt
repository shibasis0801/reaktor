package dev.shibasis.reaktor.devtools

internal actual fun millisSinceProcessStart(): Double? = runCatching {
    val perf = js("typeof performance !== 'undefined' ? performance : null") ?: return null
    (perf.now() as? Number)?.toDouble()
}.getOrNull()
