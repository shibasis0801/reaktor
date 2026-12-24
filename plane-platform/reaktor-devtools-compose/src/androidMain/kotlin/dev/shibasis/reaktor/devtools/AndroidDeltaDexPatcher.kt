package dev.shibasis.reaktor.devtools

import android.os.Build
import dalvik.system.InMemoryDexClassLoader
import dev.shibasis.reaktor.surface.compose.prototype.LiveReloadKeyRegistry
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Android ART in-memory delta DEX loader (`<500 ms` edit-to-pixel on physical Android devices).
 *
 * Loads a single-file `d8`-compiled delta DEX buffer into an [InMemoryDexClassLoader] (API 26+),
 * resolves every declared patched class, runs an optional `installHotPatch()` static hook if
 * present, and selectively invalidates matching `@Composable` functional group keys in
 * [LiveReloadKeyRegistry] so Compose immediately recomposes only patched screens.
 */
object AndroidDeltaDexPatcher {
    private val installed = AtomicReference<ClassLoader?>(null)
    private val latestOverlay = AtomicReference<ClassLoader?>(null)
    private val revisionCounter = AtomicLong(0L)

    fun install(parentClassLoader: ClassLoader) {
        if (!installed.compareAndSet(null, parentClassLoader)) return
        DeltaDexRegistry.register { request -> applyInMemory(parentClassLoader, request) }
    }

    fun activeOverlayClassLoader(): ClassLoader? = latestOverlay.get()

    private fun applyInMemory(
        parentClassLoader: ClassLoader,
        request: DeltaDexPatchRequest,
    ): DeltaDexPatchResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return DeltaDexPatchResult(
                accepted = false,
                revision = revisionCounter.get(),
                loadedClasses = 0,
                invalidatedSymbols = 0,
                detail = "In-memory delta DEX requires Android API 26+",
            )
        }
        return runCatching {
            val buffer = ByteBuffer.wrap(request.dexBytes)
            val parent = latestOverlay.get() ?: parentClassLoader
            val overlay = InMemoryDexClassLoader(buffer, parent)
            var loaded = 0
            val targets = buildList {
                addAll(request.classNames)
                request.entryClass?.takeIf(String::isNotBlank)?.let(::add)
            }.distinct()
            for (className in targets) {
                val clazz = overlay.loadClass(className)
                loaded++
                runCatching {
                    val hook = clazz.getDeclaredMethod("installHotPatch")
                    hook.isAccessible = true
                    hook.invoke(null)
                }
            }
            latestOverlay.set(overlay)
            val nextRev = revisionCounter.incrementAndGet()
            val invalidated = if (targets.isEmpty()) {
                LiveReloadKeyRegistry.invalidateAll()
            } else {
                LiveReloadKeyRegistry.invalidateClasses(targets.toSet())
            }
            DeltaDexPatchResult(
                accepted = true,
                revision = nextRev,
                loadedClasses = loaded,
                invalidatedSymbols = invalidated,
                detail = "Applied delta DEX ${request.patchId}@$nextRev ($loaded classes, $invalidated symbols invalidated)",
            )
        }.getOrElse { error ->
            DeltaDexPatchResult(
                accepted = false,
                revision = revisionCounter.get(),
                loadedClasses = 0,
                invalidatedSymbols = 0,
                detail = "Delta DEX load failed: ${error.message ?: error::class.simpleName}",
            )
        }
    }
}
