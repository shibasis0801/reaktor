package dev.shibasis.reaktor.core.backend

/**
 * The C11 library behind one dual-stack kernel and the identity this build requires of it.
 *
 * The library file is `lib` + [fileStem] in the platform's naming, found through the [pathProperty] system
 * property or on the platform library path. It exports `<symbolPrefix>_abi_version` and
 * `<symbolPrefix>_spec_fingerprint`; a library reporting another [abiVersion] or [specFingerprint] was
 * built for a different contract and is never bound.
 */
data class NativeLibrary(
    val kernel: String,
    val abiVersion: Int,
    val specFingerprint: Long,
) {
    val fileStem: String get() = "reaktor_$kernel"

    val pathProperty: String get() = "reaktor.$kernel.library"

    val symbolPrefix: String get() = "r$kernel"
}

/**
 * One kernel with two interchangeable cores: [pure], the Kotlin reference every platform runs, and the
 * C++23 core [bind] produces where this platform can load [library]. The native core is probed once, on
 * the first selection that can use it, and the two cores answer every query bit for bit alike.
 */
class DualStack<K : Any>(
    val library: NativeLibrary,
    private val pure: K,
    bind: () -> K?,
) {
    private val native: K? by lazy(bind)

    /** True when the C++23 core loaded, so [KernelBackend.Auto] selects it. */
    val hasNative: Boolean get() = native != null

    fun select(backend: KernelBackend = KernelBackend.Auto): K = when (backend) {
        KernelBackend.Auto -> native ?: pure

        KernelBackend.NativeCpp -> checkNotNull(native) {
            "lib${library.fileStem} is missing or built for another contract: " +
                "set -D${library.pathProperty}=<library file> or put it on the library path"
        }

        KernelBackend.PureKotlin -> pure
    }
}
