package dev.shibasis.reaktor.core.backend

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DualStackTest {
    private val library = NativeLibrary("probe", abiVersion = 1, specFingerprint = 7)

    @Test
    fun autoPrefersTheNativeCoreWhenItBinds() {
        val stack = DualStack(library, "pure") { "native" }
        assertEquals("native", stack.select())
        assertEquals("native", stack.select(KernelBackend.NativeCpp))
        assertEquals("pure", stack.select(KernelBackend.PureKotlin))
        assertTrue(stack.hasNative)
    }

    @Test
    fun autoFallsBackToTheKotlinCoreWhenNothingBinds() {
        val stack = DualStack(library, "pure") { null }
        assertEquals("pure", stack.select(KernelBackend.Auto))
        assertFalse(stack.hasNative)
    }

    @Test
    fun askingForAMissingNativeCoreFailsAndNamesTheLibraryProperty() {
        val stack = DualStack(library, "pure") { null }
        val failure = assertFailsWith<IllegalStateException> { stack.select(KernelBackend.NativeCpp) }
        assertTrue(library.pathProperty in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun theNativeCoreIsProbedOnceAndOnlyWhenASelectionCanUseIt() {
        var probes = 0
        val stack = DualStack(library, "pure") {
            probes += 1
            "native"
        }
        stack.select(KernelBackend.PureKotlin)
        assertEquals(0, probes)
        repeat(times = 3) { stack.select() }
        assertEquals(1, probes)
    }

    @Test
    fun aLibraryIsNamedAfterItsKernel() {
        assertEquals("reaktor_probe", library.fileStem)
        assertEquals("reaktor.probe.library", library.pathProperty)
        assertEquals("rprobe", library.symbolPrefix)
    }

    @Test
    fun theKotlinCoreIsSelectableOnEveryPlatform() =
        assertEquals(KernelBackend.PureKotlin, CoreKernel.select(KernelBackend.PureKotlin).backend)

    @Test
    fun autoRunsTheKotlinCoreWhereNoLibraryCanBind() {
        if (!NativeLibraryProbe.canBind) assertEquals(KernelBackend.PureKotlin, CoreKernel.select().backend)
    }
}
