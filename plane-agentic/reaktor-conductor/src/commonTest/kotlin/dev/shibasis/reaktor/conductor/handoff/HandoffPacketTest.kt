package dev.shibasis.reaktor.conductor.handoff

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class HandoffPacketTest {
    private val validReceipt = VerificationReceipt(
        command = ":reaktor-conductor:jvmTest",
        exitCode = 0,
        verdict = ReceiptVerdict.Passed,
        digest = "sha256:" + "a".repeat(64),
        passedCount = 42,
    )

    private fun sampleDraft(
        paths: List<String> = listOf("reaktor/plane-agentic/reaktor-conductor/src/commonMain"),
        receipts: List<VerificationReceipt> = listOf(validReceipt),
        risks: List<OpenRisk> = listOf(OpenRisk("risk-1", RiskSeverity.Low, "Follow-up docs", "Scheduled")),
    ): HandoffDraft = HandoffDraft(
        packetId = "handoff:wave4:001",
        sourceLaneId = "neon-1r",
        targetLaneId = "verifier-1",
        workspaceCommit = "bec631d4c",
        touchedPathspecs = paths,
        receipts = receipts,
        openRisks = risks,
        nextStep = NextStepContract(
            targetLaneId = "verifier-1",
            objective = "Run integration checks and merge lane changes",
            allowedPathspecs = listOf("reaktor/plane-agentic/reaktor-conductor/**"),
            requiredChecks = listOf(":reaktor-conductor:jvmTest", ":reaktor-conductor:verifyStyleStructure"),
        ),
        createdAtEpochMillis = 1_765_390_000_000L,
    )

    @Test
    fun signedHandoffVerifiesRoundTripsAndDetectsTampering() {
        val packet = HandoffPacket.createSigned(sampleDraft())
        assertTrue(packet.verifySignature())
        assertIs<HandoffValidation.Valid>(packet.validate())

        val encoded = Json.encodeToString(HandoffPacket.serializer(), packet)
        val decoded = Json.decodeFromString(HandoffPacket.serializer(), encoded)
        assertEquals(packet, decoded)
        assertTrue(decoded.verifySignature())

        val tampered = packet.copy(workspaceCommit = "deadbeef1")
        assertFalse(tampered.verifySignature())
        assertIs<HandoffValidation.Invalid>(tampered.validate())

        val unmitigatedBlocker = HandoffPacket.createSigned(
            sampleDraft(risks = listOf(OpenRisk("r-block", RiskSeverity.Blocker, "API break", mitigation = ""))),
        )
        assertIs<HandoffValidation.Invalid>(unmitigatedBlocker.validate())
    }

    @Test
    fun rejectsEmptyUnsignedPathEscapingAndInconsistentHandoffs() {
        assertFailsWith<IllegalArgumentException> {
            HandoffPacket.createSigned(sampleDraft(paths = emptyList()))
        }
        assertFailsWith<IllegalArgumentException> {
            HandoffPacket.createSigned(sampleDraft(receipts = emptyList()))
        }
        for (badPath in listOf("../escape.kt", "a/../../secret", "/etc/passwd", "~/private", "dir\\file.kt")) {
            assertFailsWith<IllegalArgumentException> {
                HandoffPacket.createSigned(sampleDraft(paths = listOf(badPath)))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            VerificationReceipt(
                command = "test",
                exitCode = 1,
                verdict = ReceiptVerdict.Passed,
                digest = "b".repeat(64),
            )
        }
        val signed = HandoffPacket.createSigned(sampleDraft())
        assertFailsWith<IllegalArgumentException> {
            signed.copy(signature = signed.signature.copy(signerLaneId = "impostor-lane"))
        }
        assertFailsWith<IllegalArgumentException> {
            signed.copy(signature = signed.signature.copy(digest = "not-a-digest"))
        }
    }
}
