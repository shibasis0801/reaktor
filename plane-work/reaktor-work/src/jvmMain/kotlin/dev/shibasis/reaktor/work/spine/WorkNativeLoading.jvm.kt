package dev.shibasis.reaktor.work.spine

internal actual fun nativeWorkSpine(): WorkSpine? {
    if (Runtime.version().feature() < 22) return null
    return try {
        NativeWorkSpine.load()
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
