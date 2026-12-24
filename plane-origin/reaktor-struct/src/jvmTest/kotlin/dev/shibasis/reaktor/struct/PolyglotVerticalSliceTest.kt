package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.ffi.tier1.InProcessFfiLink
import dev.shibasis.reaktor.ffi.tier1.PanamaFfiRuntime
import dev.shibasis.reaktor.ffi.tier2.ShmIpcLink
import dev.shibasis.reaktor.ffi.tier2.ShmIpcServiceDaemon
import dev.shibasis.reaktor.ffi.tier2.ShmRingRegion
import dev.shibasis.reaktor.ffi.tier3.NetRpcLink
import dev.shibasis.reaktor.ffi.tier3.NetRpcServer
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.over
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Zero annotations, zero manual BinaryCodec, zero structCall split — plain Service.call auto-lowers Structs!
open class DemoScoreService : Service("demo.score") {
    open val evaluate by call<ScoreReq, ScoreResp>(effect = Effect.ReadOnly)
}

class DemoScoreServer : DemoScoreService() {
    override val evaluate = super.evaluate.handleSync { req ->
        val bonus = req.primaryTag?.priority?.toDouble() ?: 0.0
        val regional = req.scoresByRegion.values.sum()
        ScoreResp(
            score = req.weight * req.count + bonus + regional * 0.01,
            tag = "kotlin:${req.label}",
            accepted = req.tier != ScoreTier.BRONZE && req.count > 0,
        )
    }
}

// Schema-less proxy service: uses the EXACT same `call<Struct, Struct>()` — no separate DynamicStruct class!
open class DynamicEchoProxyService : Service("demo.score") {
    open val evaluate by call<Struct, Struct>(effect = Effect.ReadOnly)
}

class PolyglotVerticalSliceTest {
    private fun sampleReq(): ScoreReq = ScoreReq(
        userId = 42L,
        weight = 1.5,
        label = "checkout-flow-long-string",
        count = 10,
        tags = listOf("fast", "verified", "multi-word-tag-string"),
        primaryTag = ScoreTag(key = "region", priority = 7),
        scoresByRegion = mapOf("in" to 100.0, "us" to 99.5),
        tier = ScoreTier.GOLD,
    )

    @Test
    fun kotlinServiceStructCallWorksAcrossShmAndTcpAndMatchesPolyglotFingerprint() {
        val reqCodec = Struct.codec<ScoreReq>()
        val respCodec = Struct.codec<ScoreResp>()
        val ktReqFp = "0x" + reqCodec.fingerprint.toULong().toString(16).padStart(16, '0')
        val ktRespFp = "0x" + respCodec.fingerprint.toULong().toString(16).padStart(16, '0')
        println("KOTLIN_FINGERPRINT_SCOREREQ=$ktReqFp")
        println("KOTLIN_FINGERPRINT_SCORERESP=$ktRespFp")

        // Assert exact canonical fingerprint parity with C++26 P2996 & TypeScript @reaktor/compiler!
        assertEquals("0xb2aadf1b9049b194", ktReqFp, "Kotlin K2 ScoreReq fingerprint must match C++26 & TS bit-for-bit")
        assertEquals(
            "0xe9b9514365a7bb44",
            ktRespFp,
            "Kotlin K2 ScoreResp fingerprint must match C++26 & TS bit-for-bit",
        )

        val req = sampleReq()
        val expectedScore = 1.5 * 10 + 7.0 + 199.5 * 0.01

        // Tier 2: Kotlin Service -> Kotlin Client over Zero-Copy SHM
        val shmName = "kt_slice_${System.nanoTime()}"
        ShmIpcServiceDaemon(ShmRingRegion.create(shmName, 64, 2 * 1024 * 1024), DemoScoreServer()).use { daemon ->
            daemon.start()
            ShmIpcLink(ShmRingRegion.attach(shmName)).use { shmLink ->
                val cli = DemoScoreService() over shmLink
                val resp = cli.evaluate.callSync(req)
                assertEquals("kotlin:checkout-flow-long-string", resp.tag)
                assertTrue(resp.accepted)
                assertTrue(abs(resp.score - expectedScore) < 1e-9)
            }
        }

        // Tier 3: Kotlin Service -> Typed Client AND Schema-less DynamicStruct Client over TCP
        NetRpcServer.tcp(DemoScoreServer(), port = 0).start().use { srv ->
            NetRpcLink("127.0.0.1", srv.boundPort).use { netLink ->
                val typed = DemoScoreService() over netLink
                val resp = typed.evaluate.callSync(req)
                assertEquals("kotlin:checkout-flow-long-string", resp.tag)
                assertTrue(abs(resp.score - expectedScore) < 1e-9)

                // The same RPC accepts opened blocks and typed requests through the schema-less proxy.
                val dynProxy = DynamicEchoProxyService() over netLink
                val dynReq: Struct = Struct.open(Struct.encode(req))
                val dynResp: Struct = dynProxy.evaluate.callSync(dynReq)
                assertEquals("ScoreResp", dynResp.structRoot().shapeName)
                assertEquals("kotlin:checkout-flow-long-string", dynResp["tag"].asString())
                assertTrue(dynResp["accepted"].asBoolean())
                assertTrue(abs(dynResp["score"].asDouble() - expectedScore) < 1e-9)

                // Even pass the typed `ScoreReq` directly into `call<Struct, Struct>()` polymorphically!
                val polyResp: Struct = dynProxy.evaluate.callSync(req)
                assertEquals(resp, Struct.decode<ScoreResp>(polyResp))
            }
        }
    }

    @Test
    fun liveBidirectionalKotlinAndCpp26AndTypeScriptVerticalSliceWhenArtifactsPresent() {
        val cppDylib = System.getProperty("reaktor.cpp26.dylib")?.let(Path::of)?.takeIf(Files::exists)
        val cppBin = System.getProperty("reaktor.cpp26.bin")?.let(Path::of)?.takeIf(Files::exists)
        val tsScript = System.getProperty("reaktor.ts.slice")?.let(Path::of)?.takeIf(Files::exists)
        val nodeBin = System.getProperty("reaktor.node.bin") ?: "node"
        val req = sampleReq()
        val expectedScore = 1.5 * 10 + 7.0 + 199.5 * 0.01

        if (cppDylib != null) verifyInProcessCpp(cppDylib, req, expectedScore)
        if (cppBin != null) verifyTcpCpp(cppBin, req, expectedScore)
        if (tsScript != null) verifyTcpTypeScript(tsScript, nodeBin, req, expectedScore)
    }

    private fun verifyInProcessCpp(cppDylib: Path, req: ScoreReq, expectedScore: Double) {
        val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val signature = Signature.getInstance("Ed25519").run {
            initSign(keys.private)
            update(Files.readAllBytes(cppDylib))
            sign()
        }
        fun open() = PanamaFfiRuntime.loadSigned(cppDylib, keys.public, signature, registerBuiltins = false)
        open().use { panama ->
            // Kotlin -> C++26 (in-process via P2996 rffi::export_service)
            assertEquals(0, panama.invokeNativeInit("demo_register_cpp26_score"))
            val cli = DemoScoreService() over InProcessFfiLink(panama)
            val resp = cli.evaluate.callSync(req)
            assertEquals("cpp26-inproc:checkout-flow-long-string", resp.tag)
            assertTrue(resp.accepted)
            assertTrue(abs(resp.score - expectedScore) < 1e-9)
            println("[PASS] Tier-1 In-Process Kotlin -> C++26 P2996: $resp")
        }

        // C++26 -> Kotlin (in-process via Panama upcallStub!)
        open().use { panama ->
            panama.registerService(DemoScoreServer())
            Arena.ofConfined().use { a ->
                panama.withNativeSymbol("demo_cpp26_invoke_kotlin_inproc") { sym ->
                    val invokeUpcall = Linker.nativeLinker().downcallHandle(
                        sym,
                        FunctionDescriptor.of(
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_DOUBLE,
                            ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS,
                        ),
                    )
                    val outScore = a.allocate(ValueLayout.JAVA_DOUBLE)
                    val accepted = invokeUpcall.invokeExact(panama.runtimeHandle, 99L, 2.0, 4, outScore) as Int
                    assertEquals(1, accepted)
                    val score = outScore.get(ValueLayout.JAVA_DOUBLE, 0L)
                    // 2.0 * 4 + priority(5) + regional(100.0 * 0.01) = 14.0
                    assertTrue(abs(score - 14.0) < 1e-9, "Expected 14.0 from C++26 -> Kotlin upcall, got $score")
                    println("[PASS] Tier-1 In-Process C++26 P2996 -> Kotlin Upcall: score=$score")
                }
            }
        }
    }

    private fun verifyTcpCpp(cppBin: Path, req: ScoreReq, expectedScore: Double) {
        // C++26 client calls Kotlin NetRpcServer!
        NetRpcServer.tcp(DemoScoreServer(), port = 0).start().use { ktSrv ->
            val proc = ProcessBuilder(cppBin.toString(), "--call-tcp", ktSrv.boundPort.toString())
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            assertEquals(0, proc.waitFor(), "C++26 -> Kotlin TCP call failed: $out")
            assertTrue("\"tag\":\"kotlin:checkout-flow-long-string\"" in out, "Unexpected C++26 output: $out")
            println("[PASS] Tier-3 TCP C++26 -> Kotlin: ${out.trim()}")
        }

        // Kotlin NetRpcLink calls C++26 server!
        val srvProc = ProcessBuilder(cppBin.toString(), "--serve-tcp", "0").start()
        try {
            val reader = BufferedReader(InputStreamReader(srvProc.inputStream))
            val readyLine = reader.readLine()
            val cppPort = readyLine.removePrefix("READY_PORT=").trim().toInt()
            NetRpcLink("127.0.0.1", cppPort).use { netLink ->
                val cli = DemoScoreService() over netLink
                val resp = cli.evaluate.callSync(req)
                assertEquals("cpp26:checkout-flow-long-string", resp.tag)
                assertTrue(resp.accepted)
                assertTrue(abs(resp.score - expectedScore) < 1e-9)
                println("[PASS] Tier-3 TCP Kotlin -> C++26: $resp")
            }
        } finally {
            srvProc.outputStream.write("\n".toByteArray())
            srvProc.outputStream.flush()
            srvProc.outputStream.close()
            srvProc.waitFor()
        }
    }

    private fun verifyTcpTypeScript(tsScript: Path, nodeBin: String, req: ScoreReq, expectedScore: Double) {
        // TypeScript ffiClient calls Kotlin NetRpcServer!
        NetRpcServer.tcp(DemoScoreServer(), port = 0).start().use { ktSrv ->
            val proc = ProcessBuilder(
                nodeBin,
                "--experimental-strip-types",
                tsScript.toString(),
                "--call-tcp",
                ktSrv.boundPort.toString(),
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            assertEquals(0, proc.waitFor(), "TS -> Kotlin TCP call failed: $out")
            assertTrue("\"tag\":\"kotlin:checkout-flow-long-string\"" in out, "Unexpected TS output: $out")
            println("[PASS] Tier-3 TCP TypeScript -> Kotlin: ${out.trim()}")
        }

        // Kotlin NetRpcLink calls TypeScript ffiServer!
        val tsSrvProc = ProcessBuilder(
            nodeBin,
            "--experimental-strip-types",
            tsScript.toString(),
            "--serve-tcp",
            "0",
        ).start()
        try {
            val reader = BufferedReader(InputStreamReader(tsSrvProc.inputStream))
            val readyLine = reader.readLine()
            val tsPort = readyLine.removePrefix("READY_PORT=").trim().toInt()
            NetRpcLink("127.0.0.1", tsPort).use { netLink ->
                val cli = DemoScoreService() over netLink
                val resp = cli.evaluate.callSync(req)
                assertEquals("ts:checkout-flow-long-string", resp.tag)
                assertTrue(resp.accepted)
                assertTrue(abs(resp.score - expectedScore) < 1e-9)
                println("[PASS] Tier-3 TCP Kotlin -> TypeScript: $resp")
            }
        } finally {
            tsSrvProc.outputStream.close()
            tsSrvProc.waitFor()
        }
    }
}
