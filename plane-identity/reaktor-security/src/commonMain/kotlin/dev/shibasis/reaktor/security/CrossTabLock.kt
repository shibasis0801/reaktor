package dev.shibasis.reaktor.security

/**
 * Coordinates exclusive access to persisted E2EE state across concurrent contexts
 * (e.g. multiple browser tabs sharing OPFS/IndexedDB via `navigator.locks`).
 * No-op on single-process platforms where the SecurityNode actor serializes all mutations.
 */
internal expect val securityMultiProcessStorage: Boolean

internal expect suspend fun <T> withSecurityProcessLock(name: String, block: suspend () -> T): T
