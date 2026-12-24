package dev.shibasis.reaktor.devtools

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BinaryWireAndAuthTest {

    @Test
    fun rffiFrameHeaderMatchesBitSpecAndRejectsCorruption() {
        val payload = "hello-rffi".encodeToByteArray()
        val frame = DevToolsRffiFrame(
            kind = DevToolsRffi.KIND_EVENT,
            flags = DevToolsRffi.FLAG_STRUCT_BLOCK or DevToolsRffi.FLAG_RS_DELTA,
            callId = 42,
            opIdOrStatus = DevToolsRffi.OP_STREAM_SCREEN,
            payload = payload,
        )
        val encoded = frame.encode()
        assertEquals(DevToolsRffi.HEADER_BYTES + payload.size, encoded.size)
        assertEquals('R'.code.toByte(), encoded[0])
        assertEquals('F'.code.toByte(), encoded[1])
        assertEquals(frame, DevToolsRffiFrame.decode(encoded))

        // Corrupt magic
        val badMagic = encoded.copyOf().also { it[0] = 0 }
        assertNull(DevToolsRffiFrame.decode(badMagic))

        // Truncated payload
        assertNull(DevToolsRffiFrame.decode(encoded.copyOf(encoded.size - 1)))
    }

    @Test
    fun structBlockVerifiesDigestAndAppliesRsDelta() {
        val snap1 = SemanticsSnapshot(
            nodes = List(16) { idx ->
                SemanticsNodeFact(
                    id = "node-$idx",
                    parentId = if (idx == 0) null else "node-0",
                    depth = if (idx == 0) 0 else 1,
                    role = "Button",
                    text = "Item-$idx-XXXX",
                    left = idx * 10f,
                    top = 0f,
                    right = idx * 10f + 100f,
                    bottom = 48f,
                    clickable = true,
                    recompositionCount = idx,
                )
            },
            truncated = false,
            capturedAtNanos = 1000L,
        )
        // Mutate just one node's same-length text + coordinates so image size stays equal for RSDLTA01
        val snap2 = snap1.copy(
            capturedAtNanos = 2000L,
            nodes = snap1.nodes.mapIndexed { i, n ->
                if (i == 5) n.copy(text = "Item-5-YYYY", left = 77f, recompositionCount = 99) else n
            },
        )
        val img1 = DevToolsBinaryCodecs.encodeSemanticsSnapshot(snap1)
        val img2 = DevToolsBinaryCodecs.encodeSemanticsSnapshot(snap2)

        assertEquals(snap1, DevToolsBinaryCodecs.decodeSemanticsSnapshot(img1))
        assertEquals(snap2, DevToolsBinaryCodecs.decodeSemanticsSnapshot(img2))

        // Tamper 1 bit in payload -> BlockVerifier must reject!
        val tampered = img1.copyOf().also { it[it.lastIndex - 3] = (it[it.lastIndex - 3].toInt() xor 0x01).toByte() }
        assertNull(DevToolsStructBlock.verify(tampered), "Tampered RKSTRUCT block must be rejected by digest verification")

        // RsDelta diff & patch
        val delta = DevToolsStructBlock.diffDelta(img1, img2)
        assertNotNull(delta, "Same-size minor tree change should yield compact RSDLTA01 delta")
        assertTrue(delta.size < img2.size / 2, "Delta (${delta.size}B) should be dramatically smaller than full block (${img2.size}B)")
        val patched = DevToolsStructBlock.applyDelta(img1, delta)
        assertNotNull(patched, "Valid RSDLTA01 patch should apply cleanly")
        assertContentEquals(img2, patched)
        assertEquals(snap2, DevToolsBinaryCodecs.decodeSemanticsSnapshot(patched))

        // Wrong base image must fail baseDigest check
        val wrongBase = DevToolsStructBlock.applyDelta(img2, delta)
        assertNull(wrongBase, "Applying delta against wrong base digest must fail")
    }

    @Test
    fun binaryScreenFrameAvoidsBase64InflationAndRoundTrips() {
        val rawJpeg = ByteArray(1024) { (it * 31).toByte() }
        val frame = DevToolsBinaryCodecs.BinaryScreenFrame(
            sequence = 7L,
            monotonicNanos = 123_456L,
            widthPixels = 1080,
            heightPixels = 2400,
            imageWidth = 540,
            imageHeight = 1200,
            density = 3.0f,
            jpegBytes = rawJpeg,
            treeDigest128 = ByteArray(16) { it.toByte() },
        )
        val encoded = DevToolsBinaryCodecs.encodeScreenFrame(frame)
        val decoded = DevToolsBinaryCodecs.decodeScreenFrame(encoded)
        assertNotNull(decoded)
        assertEquals(frame.sequence, decoded.sequence)
        assertEquals(frame.widthPixels, decoded.widthPixels)
        assertEquals(frame.density, decoded.density)
        assertContentEquals(rawJpeg, decoded.jpegBytes)
        assertContentEquals(frame.treeDigest128, decoded.treeDigest128)
        // Raw binary overhead is tiny (< 128B header), never +33% Base64 inflation
        assertTrue(encoded.size < rawJpeg.size + 160)
    }

    @Test
    fun priorityWireSchedulerAlwaysDrainsControlBeforeTelemetryAndBulk() = runBlocking {
        val scheduler = PriorityWireScheduler<String>()
        scheduler.offer(WirePriority.BulkMedia, "screen-1")
        scheduler.offer(WirePriority.Telemetry, "frame-1")
        scheduler.offer(WirePriority.Control, "ping-1")
        scheduler.offer(WirePriority.BulkMedia, "screen-2")
        scheduler.offer(WirePriority.Control, "describe-1")

        assertEquals("ping-1", scheduler.receiveNext())
        assertEquals("describe-1", scheduler.receiveNext())
        assertEquals("frame-1", scheduler.receiveNext())
        assertEquals("screen-1", scheduler.receiveNext())
        assertEquals("screen-2", scheduler.receiveNext())
        scheduler.close()
    }

    @Test
    fun releaseSafeModeEnforcesEd25519AuthReadOnlyDormantWakeAndPiiScrubbing() = runBlocking {
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val trustedKeyPair = kpg.generateKeyPair()
        val wrongKeyPair = kpg.generateKeyPair()
        val pubKey = AuthPublicKey(
            keyId = "eng-macbook-1",
            algorithm = AuthPublicKey.Ed25519,
            keyBytes = trustedKeyPair.public.encoded,
        )

        fun signEd25519(keyId: String, kp: java.security.KeyPair, ch: CarrierFrame.AuthChallenge): CarrierFrame.AuthResponse {
            val signer = Signature.getInstance("Ed25519")
            signer.initSign(kp.private)
            signer.update(DevToolsAuthenticator.canonicalChallengePayload(ch).encodeToByteArray())
            return CarrierFrame.AuthResponse(keyId, signer.sign().toHex())
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val policy = AgentPolicy.releaseSafe(
            allowedPublicKeys = listOf(pubKey),
            dormant = true,
            captureScreenInRelease = false,
            maxLeaseMillis = 60_000L,
        )
        val agent = DevToolsAgent(
            applicationId = "dev.reaktor.release.test",
            displayName = "ReleaseApp",
            revision = AgentRevision("1.2.3", "release", "run-9", "g-1", mappingUuid = "r8-map-abc", dsymUuid = "dsym-xyz"),
            policy = policy,
            recordVitals = false,
        )
        agent.semanticsProvider = object : SemanticsProvider {
            override suspend fun capture(rootId: String, maxDepth: Int, maxNodes: Int): SemanticsSnapshot =
                SemanticsSnapshot(
                    nodes = listOf(
                        SemanticsNodeFact(id = "title", parentId = null, depth = 0, text = "Sign In"),
                        SemanticsNodeFact(id = "email", parentId = "title", depth = 1, text = "alice@example.com", editable = true, value = "alice@example.com"),
                        SemanticsNodeFact(id = "pw", parentId = "title", depth = 1, text = "supersecret", password = true, value = "supersecret"),
                    ),
                )
        }
        val overrides = OverrideStore()
        agent.register(overrides.handler())
        agent.start()

        assertFalse(agent.awake.value, "Dormant ReleaseSafe agent must start asleep")
        assertFalse(agent.logs.enabled, "Dormant streams must start disabled")

        val port = 47_945
        val host = DevToolsHost(agent, TcpAgentTransport(port), scope)
        host.start()

        try {
            // Wake the dormant release agent with a bounded lease
            val lease = agent.wake(30_000L)
            assertNotNull(lease)
            assertTrue(agent.awake.value)
            assertTrue(agent.logs.enabled)
            delay(200)

            // 1) Wrong Ed25519 key must be rejected!
            val badAttachment = AgentAttachment("127.0.0.1", port, scope) { ch ->
                signEd25519("eng-macbook-1", wrongKeyPair, ch)
            }
            assertFails("Wrong Ed25519 signature must be rejected") {
                withTimeout(4_000) { badAttachment.attach() }
            }
            badAttachment.detach()
            delay(100)

            // 2) Trusted Ed25519 key succeeds!
            val goodAttachment = AgentAttachment("127.0.0.1", port, scope) { ch ->
                signEd25519("eng-macbook-1", trustedKeyPair, ch)
            }
            try {
                val descriptor = withTimeout(5_000) { goodAttachment.attach() }
                assertEquals(DevToolsMode.ReleaseSafe, descriptor.mode)
                assertFalse(descriptor.writable, "ReleaseSafe must advertise writable=false")
                assertEquals("r8-map-abc", descriptor.revision.mappingUuid)
                assertEquals("dsym-xyz", descriptor.revision.dsymUuid)

                // Write command MUST be refused in ReleaseSafe even when handler is registered
                val writeRes = goodAttachment.execute(AgentCapability.Overrides, "set", mapOf("key" to "k", "value" to "v"))
                assertFalse(writeRes.accepted, "Writes must be refused in ReleaseSafe")
                assertNull(overrides["k"])

                // Screenshot MUST be disabled by default in ReleaseSafe
                val shot = goodAttachment.screenshot()
                assertEquals("", shot.pngBase64)
                assertTrue(shot.unavailableReason?.contains("ReleaseSafe") == true)

                // Semantics MUST scrub editable/password PII while keeping non-sensitive labels
                val tree = goodAttachment.semantics()
                assertEquals("Sign In", tree.nodes.first { it.id == "title" }.text)
                assertEquals("[redacted:17c]", tree.nodes.first { it.id == "email" }.value)
                assertEquals("[redacted:11c]", tree.nodes.first { it.id == "pw" }.value)
                assertFalse(tree.toString().contains("alice@example.com"))
                assertFalse(tree.toString().contains("supersecret"))
            } finally {
                goodAttachment.detach()
            }
        } finally {
            host.stop()
            agent.stop()
            scope.cancel()
        }
    }

    @Test
    fun authenticatorEnforcesExpiryAndLockout() = runBlocking {
        var now = 1_000L
        val key = AuthPublicKey("k1", AuthPublicKey.HmacSha256, "secret-test-key".encodeToByteArray())
        val auth = DevToolsAuthenticator("agent-1", DevToolsMode.ReleaseSafe, listOf(key), nowMillis = { now })

        val ch = auth.issueChallenge()
        assertEquals(3_000L, ch.expiresAtMillis)

        // Valid HMAC succeeds
        val goodResp = DevToolsAuthenticator.signHmacSha256("k1", key.keyBytes, ch)
        assertTrue(auth.verify(ch, goodResp).accepted)

        // Expired challenge fails
        now = 4_000L
        assertFalse(auth.verify(ch, goodResp).accepted)

        // 2 more failures trigger lockout (total 3 consecutive failures)
        val ch2 = auth.issueChallenge()
        val badResp = CarrierFrame.AuthResponse("k1", "00".repeat(32))
        assertFalse(auth.verify(ch2, badResp).accepted)
        assertFalse(auth.verify(ch2, badResp).accepted)
        assertTrue(auth.isLockedOut(), "3 consecutive failures must engage lockout")

        // Even a valid signature must be refused while locked out
        val ch3 = auth.issueChallenge()
        val validDuringLockout = DevToolsAuthenticator.signHmacSha256("k1", key.keyBytes, ch3)
        assertFalse(auth.verify(ch3, validDuringLockout).accepted)

        // After 30s lockout expires, valid signature succeeds again
        now += DevToolsAuthenticator.DefaultLockoutMillis + 1
        assertFalse(auth.isLockedOut())
        val ch4 = auth.issueChallenge()
        assertTrue(auth.verify(ch4, DevToolsAuthenticator.signHmacSha256("k1", key.keyBytes, ch4)).accepted)
    }

    @Test
    fun reaktorCryptoEd25519MatchesRfc8032VectorsAndJdk25Signatures() = runBlocking {
        // RFC 8032 Section 7.1 Test Vector 1 (empty message)
        val pk1 = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a".fromHexOrNull()!!
        val sig1 = (
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
            ).fromHexOrNull()!!
        assertTrue(verifyEd25519Signature(pk1, ByteArray(0), sig1), "RFC 8032 vector 1 must verify")
        assertTrue(verifyEd25519SignatureSync(pk1, ByteArray(0), sig1), "RFC 8032 vector 1 sync must verify")
        assertFalse(verifyEd25519Signature(pk1, byteArrayOf(0x00), sig1), "Modified message must fail")

        // RFC 8032 Section 7.1 Test Vector 2 (1-byte message 0x72)
        val pk2 = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c".fromHexOrNull()!!
        val sig2 = (
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
            ).fromHexOrNull()!!
        assertTrue(verifyEd25519Signature(pk2, byteArrayOf(0x72), sig2), "RFC 8032 vector 2 must verify")
        val tamperedSig = sig2.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        assertFalse(verifyEd25519Signature(pk2, byteArrayOf(0x72), tamperedSig), "Flipped signature bit must fail")

        // Cross-check against 10 fresh JDK 25 Ed25519 keypairs & DevToolsSigningKey
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        repeat(10) { i ->
            val kp = kpg.generateKeyPair()
            val rawSeed = kp.private.encoded.copyOfRange(16, 48)
            val rawPub = kp.public.encoded.copyOfRange(12, 44)
            val signingKey = DevToolsSigningKey("team-$i", AuthPublicKey.Ed25519, rawSeed, rawPub)
            val msg = "reaktor-devtools-ed25519-check-$i".encodeToByteArray()
            val sig = signingKey.signBytes(msg)
            assertTrue(verifyEd25519Signature(rawPub, msg, sig), "reaktor-crypto verifier must accept JDK 25 Ed25519 sig #$i (raw 32B)")
            assertTrue(verifyEd25519Signature(kp.public.encoded, msg, sig), "reaktor-crypto verifier must accept JDK 25 Ed25519 sig #$i (SPKI 44B)")
            val badMsg = msg.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
            assertFalse(verifyEd25519Signature(rawPub, badMsg, sig), "reaktor-crypto verifier must reject modified message #$i")
        }
    }

    @Test
    fun signedWakeAndSleepUnbindAndDebugBuildAttachWithSignerWorkEndToEnd(): Unit = runBlocking {
        val kpg = KeyPairGenerator.getInstance("Ed25519")
        val teamKp = kpg.generateKeyPair()
        val attackerKp = kpg.generateKeyPair()
        val teamKey = DevToolsSigningKey(
            keyId = "team-2026",
            algorithm = AuthPublicKey.Ed25519,
            privateKeyBytes = teamKp.private.encoded.copyOfRange(16, 48),
            publicKeyBytes = teamKp.public.encoded.copyOfRange(12, 44),
        )
        val attackerKey = DevToolsSigningKey(
            keyId = "team-2026",
            algorithm = AuthPublicKey.Ed25519,
            privateKeyBytes = attackerKp.private.encoded.copyOfRange(16, 48),
            publicKeyBytes = attackerKp.public.encoded.copyOfRange(12, 44),
        )
        val pinned = DevToolsAuthenticator.parsePinnedPublicKeys("team-2026:${teamKey.publicKeyBytes.toHex()}")
        assertEquals(1, pinned.size)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val releaseAgent = DevToolsAgent(
            applicationId = "dev.reaktor.signedwake",
            displayName = "SignedWakeApp",
            policy = AgentPolicy.releaseSafe(allowedPublicKeys = pinned, dormant = true, maxLeaseMillis = 60_000L),
            recordVitals = false,
        ).also { it.start() }
        val releasePort = 47_947
        val releaseHost = DevToolsHost(releaseAgent, TcpAgentTransport(releasePort), scope).also { it.start() }

        val debugAgent = DevToolsAgent(
            applicationId = "dev.reaktor.debug.compat",
            displayName = "DebugCompatApp",
            policy = AgentPolicy(mode = DevToolsMode.DebugFull, writable = true),
            recordVitals = false,
        ).also { it.start() }
        val debugPort = 47_948
        val debugHost = DevToolsHost(debugAgent, TcpAgentTransport(debugPort), scope).also { it.start() }

        try {
            // 1) Unsigned or attacker-signed wake MUST be rejected; agent stays asleep!
            val badToken = attackerKey.signWake("dev.reaktor.signedwake", releaseAgent.epochMillis())
            assertFalse(releaseAgent.wakeFromSignedUrl(badToken.toDeepLink("app")).accepted)
            assertFalse(releaseAgent.awake.value, "Attacker wake token must not wake release agent")

            val staleToken = teamKey.signWake("dev.reaktor.signedwake", releaseAgent.epochMillis() - 120_000L)
            assertFalse(releaseAgent.wakeFromSignedUrl(staleToken.toDeepLink("app")).accepted)
            assertFalse(releaseAgent.awake.value, "Expired wake token must not wake release agent")

            // 2) Valid team-signed wake URL opens the socket
            val goodToken = teamKey.signWake("dev.reaktor.signedwake", releaseAgent.epochMillis())
            assertTrue(releaseAgent.wakeFromSignedUrl(goodToken.toDeepLink("app")).accepted)
            assertTrue(releaseAgent.awake.value)
            delay(200)

            // 3) Team key attaches cleanly to ReleaseSafe
            val teamAttachment = AgentAttachment("127.0.0.1", releasePort, scope) { ch -> teamKey.signChallenge(ch) }
            try {
                val desc = withTimeout(5_000) { teamAttachment.attach() }
                assertEquals(DevToolsMode.ReleaseSafe, desc.mode)
                assertFalse(desc.writable)
            } finally {
                teamAttachment.detach()
            }

            // 4) sleep() unbinds the socket; subsequent wake rebinds cleanly!
            releaseAgent.sleep()
            assertFalse(releaseAgent.awake.value)
            delay(250)
            assertFails("Sleeping ReleaseSafe agent must unbind its socket") {
                withTimeout(1_000) {
                    AgentAttachment("127.0.0.1", releasePort, scope) { ch -> teamKey.signChallenge(ch) }.attach()
                }
            }

            // 5) Same signer-equipped workbench STILL attaches cleanly to unauthenticated DebugFull builds!
            delay(150)
            val debugAttachment = AgentAttachment("127.0.0.1", debugPort, scope) { ch -> teamKey.signChallenge(ch) }
            try {
                val desc = withTimeout(5_000) { debugAttachment.attach() }
                assertEquals(DevToolsMode.DebugFull, desc.mode)
                assertTrue(desc.writable)
            } finally {
                debugAttachment.detach()
            }
        } finally {
            releaseHost.stop()
            debugHost.stop()
            releaseAgent.stop()
            debugAgent.stop()
            scope.cancel()
        }
    }

    @Test
    fun liveRffiBinaryWireDeliversRawScreenFramesRsDeltaSemanticsAndKindCreditFlowControl(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val agent = DevToolsAgent(
            applicationId = "dev.reaktor.binary.live",
            displayName = "BinaryLiveApp",
            policy = AgentPolicy(mode = DevToolsMode.DebugFull, writable = true),
            recordVitals = false,
        )
        var tick = 0
        agent.semanticsProvider = object : SemanticsProvider {
            override suspend fun capture(rootId: String, maxDepth: Int, maxNodes: Int): SemanticsSnapshot {
                val step = ++tick
                return SemanticsSnapshot(
                    nodes = List(12) { idx ->
                        SemanticsNodeFact(
                            id = "node-$idx",
                            parentId = if (idx == 0) null else "node-0",
                            depth = if (idx == 0) 0 else 1,
                            role = "Button",
                            text = if (idx == 3) "Label-step-$step" else "Item-$idx-fixed",
                            left = idx * 10f,
                            top = 0f,
                            right = idx * 10f + 100f,
                            bottom = 48f,
                            clickable = true,
                            recompositionCount = if (idx == 3) step else idx,
                        )
                    },
                    truncated = false,
                    capturedAtNanos = step * 1_000L,
                )
            }
        }
        agent.start()

        val sockDir = Files.createTempDirectory(Path.of("/tmp"), "rk-rffi-")
        val sockPath = sockDir.resolve("live.sock")
        val host = DevToolsHost(agent, UnixDomainAgentTransport(sockPath), scope)
        host.start()

        try {
            withTimeout(5_000) {
                while (!Files.exists(sockPath)) delay(20)
            }
            delay(50)
            val attachment = AgentAttachment(scope, dial = { dialUnixDomain(sockPath) })
            try {
                val desc = withTimeout(5_000) { attachment.attach() }
                assertEquals("dev.reaktor.binary.live", desc.applicationId)
                assertEquals(DevToolsProtocol.WireRffi1, attachment.wireProtocol.value, "Should negotiate live RFFI/1 binary wire")
                assertTrue(attachment.ping(2_000L), "Binary KIND_PING/KIND_PONG must succeed")

                // 1) Semantics RPC uses RKSTRUCT then RSDLTA01 on second call with matching tree size
                val s1 = attachment.semantics()
                assertEquals("Label-step-1", s1.nodes[3].text)
                assertEquals(0L, attachment.rsDeltaHits.value)
                val s2 = attachment.semantics()
                assertEquals("Label-step-2", s2.nodes[3].text)
                assertEquals(2, s2.nodes[3].recompositionCount)
                assertTrue(attachment.rsDeltaHits.value >= 1L, "Second semantics call must hit RSDLTA01 delta path")

                // 2) KIND_CREDIT backpressured FrameVitals stream delivers binary RKSTRUCT frames
                val receivedFrames = mutableListOf<AgentFact.Frame>()
                val frameCollector = launch {
                    attachment.facts.collect { (cap, fact) ->
                        if (cap == AgentCapability.FrameVitals && fact is AgentFact.Frame) {
                            receivedFrames += fact
                        }
                    }
                }
                attachment.subscribe(AgentCapability.FrameVitals, sinceSequence = 0L, initialCredits = 4)
                delay(80)
                repeat(12) { i ->
                    agent.frames.emit { seq, nanos ->
                        AgentFact.Frame(seq, nanos, durationMillis = 8.0 + i * 0.5, jank = i % 4 == 0, frameIntervalMillis = 16.67)
                    }
                }
                withTimeout(5_000) {
                    while (receivedFrames.size < 12) delay(20)
                }
                frameCollector.cancel()
                assertEquals(12, receivedFrames.size)
                assertTrue(attachment.creditGrantsSent.value >= 2L, "Should send KIND_CREDIT replenishment grants across 12 frames with window=4")

                // 3) Live Screen stream delivers raw JPEG bytes with ZERO Base64 + RSDLTA01 companion semantics
                val receivedScreens = mutableListOf<AgentFact.Screen>()
                val screenCollector = launch {
                    attachment.facts.collect { (cap, fact) ->
                        if (cap == AgentCapability.Screen && fact is AgentFact.Screen) {
                            receivedScreens += fact
                        }
                    }
                }
                attachment.subscribe(AgentCapability.Screen, sinceSequence = 0L, initialCredits = 4)
                delay(80)
                val rawJpeg1 = ByteArray(512) { (it * 7 + 1).toByte() }
                val rawJpeg2 = ByteArray(512) { (it * 11 + 3).toByte() }
                val deltaBefore = attachment.rsDeltaHits.value
                agent.screen.emit { seq, nanos ->
                    AgentFact.Screen(
                        sequence = seq,
                        monotonicNanos = nanos,
                        widthPixels = 1080,
                        heightPixels = 2400,
                        imageWidth = 540,
                        imageHeight = 1200,
                        jpegBase64 = "",
                        density = 3.0f,
                        nodes = s1.nodes,
                        jpegBytes = rawJpeg1,
                    )
                }
                delay(80)
                agent.screen.emit { seq, nanos ->
                    AgentFact.Screen(
                        sequence = seq,
                        monotonicNanos = nanos,
                        widthPixels = 1080,
                        heightPixels = 2400,
                        imageWidth = 540,
                        imageHeight = 1200,
                        jpegBase64 = "",
                        density = 3.0f,
                        nodes = s2.nodes,
                        jpegBytes = rawJpeg2,
                    )
                }
                withTimeout(5_000) {
                    while (receivedScreens.size < 2) delay(20)
                }
                screenCollector.cancel()
                assertEquals("", receivedScreens[0].jpegBase64, "Binary screen stream must avoid Base64")
                assertContentEquals(rawJpeg1, receivedScreens[0].jpegBytes)
                assertEquals("Label-step-1", receivedScreens[0].nodes?.get(3)?.text)
                assertContentEquals(rawJpeg2, receivedScreens[1].jpegBytes)
                assertEquals("Label-step-2", receivedScreens[1].nodes?.get(3)?.text)
                assertTrue(attachment.rsDeltaHits.value > deltaBefore, "Consecutive screen semantics must use RSDLTA01 delta")
            } finally {
                attachment.detach()
            }
        } finally {
            host.stop()
            agent.stop()
            scope.cancel()
            runCatching { Files.deleteIfExists(sockPath); Files.deleteIfExists(sockDir) }
        }
    }

    @Test
    fun legacyNdjsonClientRemainsCompatibleWithBinaryDevToolsHost(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val agent = DevToolsAgent(
            applicationId = "dev.reaktor.ndjson.compat",
            displayName = "LegacyCompatApp",
            policy = AgentPolicy(mode = DevToolsMode.DebugFull, writable = true),
            recordVitals = false,
        ).also { it.start() }

        val sockDir = Files.createTempDirectory(Path.of("/tmp"), "rk-ndj-")
        val sockPath = sockDir.resolve("compat.sock")
        val host = DevToolsHost(agent, UnixDomainAgentTransport(sockPath), scope).also { it.start() }

        try {
            withTimeout(5_000) { while (!Files.exists(sockPath)) delay(20) }
            delay(50)
            // Wrap BinaryPeerChannel as a plain text-only PeerChannel to simulate an older NDJSON client
            val textOnly = AgentAttachment(scope, dial = {
                val raw = dialUnixDomain(sockPath)
                object : PeerChannel {
                    override val incoming = raw.incoming
                    override suspend fun send(message: String) = raw.send(message)
                    override suspend fun close() = raw.close()
                }
            })
            try {
                val desc = withTimeout(5_000) { textOnly.attach() }
                assertEquals("dev.reaktor.ndjson.compat", desc.applicationId)
                assertEquals(DevToolsProtocol.WireJsonV1, textOnly.wireProtocol.value)
                assertTrue(textOnly.ping(2_000L))
            } finally {
                textOnly.detach()
            }
        } finally {
            host.stop()
            agent.stop()
            scope.cancel()
            runCatching { Files.deleteIfExists(sockPath); Files.deleteIfExists(sockDir) }
        }
    }
}
