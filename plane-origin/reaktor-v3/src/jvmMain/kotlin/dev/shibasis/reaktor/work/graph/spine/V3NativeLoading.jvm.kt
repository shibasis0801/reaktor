package dev.shibasis.reaktor.work.graph.spine

internal actual fun nativeV3Spine(): V3Spine? {
    if (Runtime.version().feature() < 22) return null
    return try {
        NativeV3Spine.load()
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
