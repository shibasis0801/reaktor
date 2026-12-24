package dev.shibasis.reaktor.service.kernel

import dev.shibasis.reaktor.core.backend.NativeLibraryProbe

internal actual fun nativeServiceKernel(): ServiceKernel? =
    NativeLibraryProbe.bind(ServiceKernel.Library, ::CppServiceKernel)
