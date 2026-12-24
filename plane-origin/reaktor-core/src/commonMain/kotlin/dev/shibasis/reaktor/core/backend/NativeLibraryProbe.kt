package dev.shibasis.reaktor.core.backend

/**
 * Loads the C11 libraries of dual-stack kernels at run time. The JVM binds them through Panama FFM;
 * Android, iOS and JavaScript run the Kotlin cores, and native hosts link the libraries directly.
 */
expect object NativeLibraryProbe {
    /** True when this runtime can bind a C11 library at run time. */
    val canBind: Boolean
}
