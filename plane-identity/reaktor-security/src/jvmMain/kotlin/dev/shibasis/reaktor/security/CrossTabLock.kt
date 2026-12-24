package dev.shibasis.reaktor.security

internal actual val securityMultiProcessStorage: Boolean = false

internal actual suspend fun <T> withSecurityProcessLock(name: String, block: suspend () -> T): T = block()
