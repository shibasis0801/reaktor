package dev.shibasis.reaktor.auth

internal actual fun nativeAuthEngine(): AuthPolicyEngine? {
    if (Runtime.version().feature() < 22) return null
    return try {
        NativeAuthEngine.load()
    } catch (_: LinkageError) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IllegalStateException) {
        null
    } catch (_: SecurityException) {
        null
    }
}
