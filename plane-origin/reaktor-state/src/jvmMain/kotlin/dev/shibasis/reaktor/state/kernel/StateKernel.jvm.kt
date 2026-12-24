package dev.shibasis.reaktor.state.kernel

import dev.shibasis.reaktor.core.backend.NativeLibraryProbe

internal actual fun nativeStateKernel(): StateKernel? = NativeLibraryProbe.bind(StateKernel.Library, ::CppStateKernel)
