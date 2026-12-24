package dev.shibasis.reaktor.ffi.prototype

import dev.shibasis.reaktor.ffi.interop.kernel.InteropKernel
import dev.shibasis.reaktor.state.assertValid
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class HotSwapFlowRuntimeTest {

    private class FakeKernel(private val hostMemory: MutableMap<String, ByteArray>) : InteropKernel {
        var attachedRffi: Long = 0L
        var loadedSource: String = ""
        var closed: Boolean = false

        override fun callNative(module: String, operation: String, request: String): String = ""

        @OptIn(ExperimentalEncodingApi::class)
        override fun callTypeScript(module: String, operation: String, request: String): String {
            if (operation == HotSwapFlowRuntime.OP_FINGERPRINT) {
                return loadedSource.substringAfter("fp:", "").substringBefore(";")
            }
            if (operation == "echo") {
                val tag = loadedSource.substringAfter("tag:", "v0").substringBefore(";")
                val input = Base64.decode(request)
                hostMemory["last"] = input
                return Base64.encode(("$tag:").encodeToByteArray() + input)
            }
            if (operation == "recall") {
                return Base64.encode(hostMemory["last"] ?: ByteArray(0))
            }
            error("Unsupported operation: $operation")
        }

        override fun evaluate(source: String, sourceName: String) {
            if (source.contains("CRASH_BOOT")) error("syntax error in staged bundle")
            loadedSource = source
        }

        override fun attachRffiRuntime(handle: Long) {
            attachedRffi = handle
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun lifecycleStateMachineIsValid() {
        HotSwapLifecycle.assertValid()
    }

    @Test
    fun atomicSwapPreservesHostStateAndRejectsDriftedOrBrokenBundles() {
        val hostMemory = LinkedHashMap<String, ByteArray>()
        val created = mutableListOf<FakeKernel>()
        val runtime = HotSwapFlowRuntime(
            runtimeFactory = { FakeKernel(hostMemory).also(created::add) },
            sharedRffiHandle = 0xCAFE_BABEL,
        )

        val v1 = FlowBundle("checkout", 1L, "fp:sha-v1;tag:v1;".encodeToByteArray(), expectedFingerprint = "sha-v1")
        val boot = assertIs<SwapOutcome.Activated>(runtime.install(v1))
        assertEquals(HotSwapPhase.Ready, runtime.phase)
        assertEquals(1L, boot.generation)
        assertEquals(0xCAFE_BABEL, created[0].attachedRffi)

        val reply1 = runtime.invokeStruct("echo", "ping".encodeToByteArray())
        assertContentEquals("v1:ping".encodeToByteArray(), reply1)

        val drift = FlowBundle("checkout", 2L, "fp:sha-BAD;tag:v2;".encodeToByteArray(), expectedFingerprint = "sha-v1")
        assertIs<SwapOutcome.DriftRejected>(runtime.install(drift))
        assertEquals(HotSwapPhase.Ready, runtime.phase)
        assertTrue(created[1].closed, "Rejected staged VM must be closed")
        assertContentEquals("v1:ping".encodeToByteArray(), runtime.invokeStruct("echo", "ping".encodeToByteArray()))

        val broken = FlowBundle("checkout", 3L, "CRASH_BOOT".encodeToByteArray(), expectedFingerprint = "sha-v1")
        assertIs<SwapOutcome.Failed>(runtime.install(broken))
        assertEquals(HotSwapPhase.Ready, runtime.phase)

        val v2 = FlowBundle("checkout", 4L, "fp:sha-v1;tag:v2;".encodeToByteArray(), expectedFingerprint = "sha-v1")
        val swapped = assertIs<SwapOutcome.Activated>(runtime.install(v2))
        assertEquals(2L, swapped.generation)
        assertTrue(created[0].closed, "Previous active VM must close after atomic swap")
        assertContentEquals("ping".encodeToByteArray(), runtime.invokeStruct("recall", ByteArray(0)))
        assertContentEquals("v2:ok".encodeToByteArray(), runtime.invokeStruct("echo", "ok".encodeToByteArray()))

        runtime.close()
        assertEquals(HotSwapPhase.Closed, runtime.phase)
    }
}
