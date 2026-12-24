package dev.shibasis.reaktor.core.backend

import kotlin.js.JsExport

/**
 * Which core runs a dual-stack kernel. Every Reaktor kernel that pairs a pure Kotlin core with a C++23
 * core behind a frozen C11 ABI resolves this the same way, through [DualStack].
 */
@JsExport
enum class KernelBackend {
    /** The C++23 core when its library loads with this build's ABI and spec, the Kotlin core otherwise. */
    Auto,

    /** The C++23 core only. Asking for it where no compatible library loads fails; it never falls back. */
    NativeCpp,

    /** The Kotlin reference core, available on every platform. */
    PureKotlin,
}
