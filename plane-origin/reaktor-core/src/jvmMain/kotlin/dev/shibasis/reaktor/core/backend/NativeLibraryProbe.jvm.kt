package dev.shibasis.reaktor.core.backend

import java.lang.foreign.Arena
import java.lang.foreign.SymbolLookup
import java.nio.file.Path

actual object NativeLibraryProbe {
    private const val PANAMA_RELEASE = 22

    actual val canBind: Boolean = Runtime.version().feature() >= PANAMA_RELEASE

    /**
     * Binds [library] with [create], or returns null when the library is absent, fails to load, or reports
     * another ABI version or spec fingerprint. A missing native core is a fallback, so this never throws.
     */
    fun <K : Any> bind(library: NativeLibrary, create: (NativeSymbols) -> K): K? {
        if (!canBind) return null
        return try {
            NativeSymbols(lookup(library)).takeIf { it.matches(library) }?.let(create)
        } catch (_: LinkageError) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IllegalStateException) {
            null
        } catch (_: IllegalCallerException) {
            null
        }
    }

    private fun lookup(library: NativeLibrary): SymbolLookup {
        val file = System.getProperty(library.pathProperty)?.takeIf(String::isNotBlank)
        if (file != null) return SymbolLookup.libraryLookup(Path.of(file), Arena.global())
        System.loadLibrary(library.fileStem)
        return SymbolLookup.loaderLookup()
    }
}
