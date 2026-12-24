package dev.shibasis.reaktor.service.kernel

import dev.shibasis.reaktor.core.backend.GoldenVectors
import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.core.backend.NativeLibraryProbe
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.McpExposure
import dev.shibasis.reaktor.service.contract.fnv1a32
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ServiceKernelParityTest {
    private val vectors = GoldenVectors.of(ServiceKernel.Library)
    private val cores = listOf(KernelBackend.PureKotlin, KernelBackend.NativeCpp).map(ServiceKernel::select)

    @Test
    fun theVectorsWereWrittenFromThisSpec() = assertEquals(ServiceKernel.Library.specFingerprint, vectors.fingerprint)

    @Test
    fun bothCoresAnswerEveryVectorAsTheSpecDoes() {
        assertEquals(emptyList(), vectors.mismatches(cores, ServiceParityLanguage::answer))
    }

    @Test
    fun bothCoresHashRandomBytesAlike() {
        val random = Random(seed = 0x0B17)
        repeat(times = 20_000) { index ->
            val bytes = randomBytes(random)
            assertAgree("bytes $index: ${bytes.hex()}") { it.opId(bytes) }
        }
    }

    @Test
    fun bothCoresHashRandomStringsAsTheirUtf8() {
        val random = Random(seed = 0x57A6)
        repeat(times = 20_000) { index ->
            val text = randomText(random)
            val ids = cores.flatMap { core -> listOf(core.opId(text), core.opId(text.utf8())) }
            assertEquals(1, ids.distinct().size, "text $index: ${text.map { it.code }}")
        }
    }

    @Test
    fun bothCoresClassifyEveryStatusAlike() {
        val statuses = (-1_000..70_000) + listOf(Int.MIN_VALUE, Int.MAX_VALUE)
        statuses.forEach { status -> assertAgree("status $status") { it.classify(status) } }
    }

    @Test
    fun bothCoresAgreeOnEveryRetry() {
        val flags = listOf(false, true).flatMap { notExecuted -> listOf(notExecuted to false, notExecuted to true) }
        val cases = FailureKind.entries.flatMap { kind -> RETRY_STATUSES.map { status -> kind to status } }
        cases.forEach { (kind, status) ->
            flags.forEach { (ran, retriable) ->
                assertAgree("$kind $status $ran $retriable") { it.mayRetry(kind, status, ran, retriable) }
            }
        }
    }

    @Test
    fun bothCoresAgreeOnEveryVisibility() {
        McpExposure.entries.forEach { exposure ->
            Effect.entries.forEach { effect -> assertAgree("$exposure $effect") { it.mcpVisibility(exposure, effect) } }
        }
    }

    @Test
    fun autoRunsTheNativeCoreWhereItLoads() {
        assertEquals(KernelBackend.NativeCpp, ServiceKernel.select().backend)
        assertEquals(ServiceKernel.select(KernelBackend.PureKotlin).opId("logs.tail"), fnv1a32("logs.tail"))
    }

    @Test
    fun aLibraryBuiltForAnotherSpecIsNeverBound() {
        val drifted = ServiceKernel.Library.copy(specFingerprint = ServiceKernel.Library.specFingerprint xor 1L)
        assertNull(NativeLibraryProbe.bind(drifted, ::CppServiceKernel))
    }

    private fun assertAgree(what: String, query: (ServiceKernel) -> Any) {
        val (pure, native) = cores.map { core -> runCatching { query(core) }.getOrElse { it::class } }
        assertEquals(pure, native, what)
    }

    private fun randomBytes(random: Random): ByteArray = when (random.nextInt(3)) {
        0 -> ByteArray(random.nextInt(0, 16)) { random.nextInt(256).toByte() }
        1 -> randomText(random).utf8()
        else -> randomText(random).utf8().also { it.corrupt(random) }
    }

    private fun ByteArray.corrupt(random: Random) {
        if (isNotEmpty()) this[random.nextInt(size)] = random.nextInt(256).toByte()
    }

    private fun randomText(random: Random): String = CharArray(random.nextInt(0, 24)) {
        when (random.nextInt(5)) {
            0 -> Char(random.nextInt(0xD800, 0xE000))
            1 -> Char(random.nextInt(0x80, 0x800))
            2 -> Char(random.nextInt(0xE000, 0x10000))
            else -> Char(random.nextInt(0x20, 0x7F))
        }
    }.concatToString()

    private fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private companion object {
        val RETRY_STATUSES = listOf(Int.MIN_VALUE, -1, 0, 408, 429, 500, 501, 503, 504, Int.MAX_VALUE)
    }
}
