package dev.shibasis.reaktor.core.utils

import dev.shibasis.reaktor.core.time.Clock
import dev.shibasis.reaktor.core.time.SystemClock

/** Existing epoch callers share the same time source as deadlines and caches. */
fun epochTime(): Long = epochTime(SystemClock)

fun epochTime(clock: Clock): Long = clock.nowMillis()
