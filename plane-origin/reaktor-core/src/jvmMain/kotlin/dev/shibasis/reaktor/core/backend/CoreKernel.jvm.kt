package dev.shibasis.reaktor.core.backend

internal actual fun nativeCoreKernel(): CoreKernel? = NativeLibraryProbe.bind(CoreKernel.Library, ::CppCoreKernel)
