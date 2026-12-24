package dev.shibasis.reaktor.core.backend

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreKernelParityTest {
    private val vectors = GoldenVectors.of(CoreKernel.Library)
    private val cores = listOf(CoreKernel.select(KernelBackend.PureKotlin), CoreKernel.select(KernelBackend.NativeCpp))

    @Test
    fun theVectorsWereWrittenFromThisSpec() = assertEquals(CoreKernel.Library.specFingerprint, vectors.fingerprint)

    @Test
    fun bothCoresAnswerEveryVectorAsTheSpecDoes() {
        assertEquals(emptyList(), vectors.mismatches(cores) { core, row -> core.answer(row) })
        assertTrue(vectors.rows.map(GoldenVector::operation).toSet().size >= OPERATIONS, "${vectors.rows.size} rows")
    }

    @Test
    fun eachCoreReportsItsBackend() =
        assertEquals(listOf(KernelBackend.PureKotlin, KernelBackend.NativeCpp), cores.map(CoreKernel::backend))

    @Test
    fun autoSelectsTheNativeCoreWhenItsLibraryLoads() =
        assertEquals(KernelBackend.NativeCpp, CoreKernel.select().backend)

    @Test
    fun aLibraryBuiltForAnotherSpecIsNeverBound() =
        assertNull(NativeLibraryProbe.bind(CoreKernel.Library.copy(specFingerprint = 0), ::CppCoreKernel))

    @Test
    fun aLibraryBuiltForAnotherAbiIsNeverBound() =
        assertNull(NativeLibraryProbe.bind(CoreKernel.Library.copy(abiVersion = 0), ::CppCoreKernel))

    @Test
    fun autoFallsBackToTheKotlinCoreWhenNoLibraryLoads() {
        val absent = NativeLibrary("absent", abiVersion = 1, specFingerprint = 0)
        val stack = DualStack<CoreKernel>(absent, PureCoreKernel) { NativeLibraryProbe.bind(absent, ::CppCoreKernel) }
        assertEquals(KernelBackend.PureKotlin, stack.select().backend)
    }

    private companion object {
        const val OPERATIONS = 11
    }
}
