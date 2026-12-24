package dev.shibasis.reaktor.graph.kernel

import dev.shibasis.reaktor.core.backend.NativeLibraryProbe

internal actual fun nativeGraphKernel(): GraphKernel? = NativeLibraryProbe.bind(GraphKernel.Library, ::CppGraphKernel)
