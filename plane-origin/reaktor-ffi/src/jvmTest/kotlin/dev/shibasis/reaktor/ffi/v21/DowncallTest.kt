package dev.shibasis.reaktor.ffi.v21

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier1.DowncallMode
import dev.shibasis.reaktor.ffi.tier1.DowncallPolicy
import dev.shibasis.reaktor.ffi.retirement.loadTestRuntime
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class DowncallTest {
    @Test
    fun onlyDeclaredLeavesCanUseCriticalAndNestedUpcallsDisableIt() {
        val leaf = RffiProtocol.RFFI_OP_LEAF
        assertEquals(DowncallMode.STANDARD, DowncallPolicy.select(0))
        assertEquals(DowncallMode.STANDARD, DowncallPolicy.select(2))
        assertEquals(DowncallMode.LEAF, DowncallPolicy.select(leaf))
        DowncallPolicy.fromUpcall {
            assertEquals(DowncallMode.STANDARD, DowncallPolicy.select(leaf))
            DowncallPolicy.fromUpcall { assertEquals(DowncallMode.STANDARD, DowncallPolicy.select(leaf)) }
            assertEquals(DowncallMode.STANDARD, DowncallPolicy.select(leaf))
        }
        assertEquals(DowncallMode.LEAF, DowncallPolicy.select(leaf))
    }

    @Test
    fun declaredLeafCanBeReplacedByManagedHandlerWhenNativeLibraryIsPresent() {
        val library = System.getProperty("rffi.native.lib") ?: System.getenv("RFFI_NATIVE_LIB") ?: return
        loadTestRuntime(Path.of(library)).use { runtime ->
            assertEquals(DowncallMode.STANDARD, runtime.mode(1))
            assertEquals(DowncallMode.LEAF, runtime.mode(10))
            val request = ByteArray(8).also { RffiProtocol.putI64LE(it, 0, 3) }
            val response = ByteArray(8)
            assertEquals(8, runtime.callSyncLen(10, request, 0, 8, response, 0, 8))
            assertEquals(100L, RffiProtocol.getI64LE(response, 0))
            val status = runtime.registerUpcall(10) { input ->
                assertEquals(DowncallMode.STANDARD, runtime.mode(11))
                input.reversedArray()
            }
            assertEquals(RffiProtocol.OK, status)
            assertEquals(DowncallMode.STANDARD, runtime.mode(10))
            assertEquals(8, runtime.callSyncLen(10, request, 0, 8, response, 0, 8))
            assertContentEquals(request.reversedArray(), response)
        }
    }
}
