package dev.shibasis.reaktor.ffi.retirement

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier1.DowncallMode
import dev.shibasis.reaktor.ffi.tier1.DowncallPolicy
import dev.shibasis.reaktor.ffi.tier1.NativeAbi
import dev.shibasis.reaktor.ffi.tier1.PanamaFfiRuntime
import dev.shibasis.reaktor.ffi.tier1.SignedLibrary
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.HexFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class TestSigner {
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val publicKey get() = keys.public

    fun sign(path: Path): ByteArray = Signature.getInstance("Ed25519").run {
        initSign(keys.private)
        update(Files.readAllBytes(path))
        sign()
    }
}

internal fun loadTestRuntime(path: Path, registerBuiltins: Boolean = true): PanamaFfiRuntime {
    val signer = TestSigner()
    return PanamaFfiRuntime.loadSigned(path, signer.publicKey, signer.sign(path), registerBuiltins)
}

class NativeRetirementTest {
    @Test
    fun structHeaderBoundsMatchNativeOffsets() {
        val block = ByteArray(96)
        RffiProtocol.putI32LE(block, 0, RffiProtocol.RKSTRUCT_MAGIC_LO)
        RffiProtocol.putI32LE(block, 4, RffiProtocol.RKSTRUCT_MAGIC_HI)
        block[10] = 1
        RffiProtocol.putI64LE(block, 16, block.size.toLong())
        RffiProtocol.putI32LE(block, 40, 1)
        RffiProtocol.putI32LE(block, 44, 8)
        assertEquals(RffiProtocol.OK, RffiProtocol.verifyStructBlock(block))
        assertEquals(RffiProtocol.ERR_BAD_STRUCT_BLOCK, RffiProtocol.verifyStructBlock(block, Int.MAX_VALUE, 96))
        for (ref in listOf(0, 7, 9, 64, -1)) {
            RffiProtocol.putI32LE(block, 44, ref)
            assertEquals(RffiProtocol.ERR_BAD_STRUCT_BLOCK, RffiProtocol.verifyStructBlock(block))
        }
        RffiProtocol.putI32LE(block, 44, 8)
        block[10] = 2
        assertEquals(RffiProtocol.ERR_BAD_STRUCT_BLOCK, RffiProtocol.verifyStructBlock(block))
        assertFailsWith<IllegalArgumentException> { RffiProtocol.wrapStructBlock(0, block, 0, Int.MAX_VALUE) }
    }

    @Test
    fun headerAndSwiftMirrorMatchTheRuntimePin() {
        val module = listOf(Path.of(""), Path.of("plane-origin/reaktor-ffi"), Path.of("reaktor/plane-origin/reaktor-ffi"))
            .first { Files.isRegularFile(it.resolve("src/commonMain/cpp/include/reaktor/ffi/RffiAbi.h")) }
        val header = Files.readAllBytes(module.resolve("src/commonMain/cpp/include/reaktor/ffi/RffiAbi.h"))
        val swift = Files.readAllBytes(module.resolve("bindings/swift/Sources/CReaktorFfi/include/reaktor/ffi/RffiAbi.h"))
        assertContentEquals(header, swift)
        val binding = Files.readString(module.resolve("bindings/swift/Sources/ReaktorFfi/ReaktorFfi.swift"))
        val swiftWords = Regex("0x([0-9a-f]{8})").findAll(binding.substringAfter("static let identity"))
            .take(8).joinToString("") { it.groupValues[1] }
        assertEquals(NativeAbi.HEADER_SHA256, swiftWords)
        val digest = MessageDigest.getInstance("SHA-256").digest(header)
        assertEquals(NativeAbi.HEADER_SHA256, HexFormat.of().formatHex(digest))
        assertEquals(DowncallMode.STANDARD, DowncallPolicy.select(RffiProtocol.RFFI_OP_LEAF or 2))
    }

    @Test
    fun signedSnapshotSurvivesSourceReplacementAndRejectsTampering() {
        val file = Files.createTempFile("rffi-signature", ".bin")
        try {
            val bytes = byteArrayOf(9, 2, 3)
            Files.write(file, bytes)
            val signer = TestSigner()
            val signature = signer.sign(file)
            val library = SignedLibrary.verify(file, signer.publicKey, signature)
            library.use {
                Files.write(file, byteArrayOf(4))
                assertContentEquals(bytes, Files.readAllBytes(it.path))
                assertFailsWith<IllegalStateException> { SignedLibrary.verify(file, signer.publicKey, signature) }
            }
            assertFalse(Files.exists(library.path.parent))
            assertFailsWith<IllegalArgumentException> { SignedLibrary.verify(file, signer.publicKey, ByteArray(0)) }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun repeatedStartStopOwnsServersMappingsAndStubs() {
        val library = System.getProperty("rffi.native.lib") ?: System.getenv("RFFI_NATIVE_LIB") ?: return
        val path = Path.of(library)
        val signer = TestSigner()
        val signature = signer.sign(path)
        val directory = Files.createTempDirectory("rffi-shm")
        try {
            repeat(12) { cycle ->
                val runtime = PanamaFfiRuntime.loadSigned(path, signer.publicKey, signature)
                val channelPath = directory.resolve("ring-$cycle")
                runtime.use {
                    it.createNativeShm(channelPath.toString())
                    val (_, port) = it.startNativeNetServer()
                    assertTrue(port > 0)
                    assertEquals(RffiProtocol.OK, it.registerUpcall(50) { input -> input })
                    assertEquals(0, it.callSyncLen(50, byteArrayOf(), 0, 0, byteArrayOf(), 0, 0))
                    assertFailsWith<IllegalArgumentException> {
                        it.callSyncAlloc(50, byteArrayOf(), 0, 0, 0, Int.MAX_VALUE, "oversize")
                    }
                }
                runtime.close()
                assertFalse(Files.exists(channelPath))
                assertFailsWith<IllegalStateException> { runtime.registerBuiltinOps() }
            }
        } finally {
            Files.deleteIfExists(directory)
        }
    }

    @Test
    fun timeoutFencesNewCallsButKeepsExecutingCallbackPinnedUntilRetry() {
        val library = System.getProperty("rffi.native.lib") ?: System.getenv("RFFI_NATIVE_LIB") ?: return
        val path = Path.of(library)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val result = AtomicInteger(-1)
        val runtime = loadTestRuntime(path)
        runtime.use {
            assertEquals(RffiProtocol.OK, runtime.registerUpcall(51) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                byteArrayOf(1)
            })
            val caller = thread {
                result.set(runtime.callSyncLen(51, byteArrayOf(), 0, 0, ByteArray(1), 0, 1))
            }
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS))
                assertFailsWith<IllegalStateException> { runtime.close() }
                assertFailsWith<IllegalStateException> { runtime.registerBuiltinOps() }
            } finally {
                release.countDown()
                caller.join(2000)
            }
            assertFalse(caller.isAlive)
            assertEquals(1, result.get())
        }
    }
}
