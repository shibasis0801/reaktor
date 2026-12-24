package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.schema.RsLimits
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.test.Test
import kotlin.test.assertEquals

class VerifierRulesTest {

    @Test
    fun verifierRejectsInvalidHeaderAndDigest() {
        val valid = TestFixtures.buildSamplePeople(4, features = 0)
        assertEquals(RsStatus.OK, BlockVerifier.verify(valid).code)

        assertEquals(
            RsStatus.ERR_BAD_MAGIC,
            BlockVerifier.verify(
                valid.copyOf().also {
                    it[0] = 'X'.code.toByte()
                }
            ).code
        )
        assertEquals(
            RsStatus.ERR_UNSUPPORTED_VERSION,
            BlockVerifier.verify(
                valid.copyOf().also {
                    LittleEndianOps.putU16(it, StructSpec.HDR_OFF_MAJOR, 9)
                }
            ).code
        )
        assertEquals(
            RsStatus.ERR_UNKNOWN_FEATURE,
            BlockVerifier.verify(
                valid.copyOf().also {
                    LittleEndianOps.putI32(it, StructSpec.HDR_OFF_FEATURES, 0x40000000)
                }
            ).code
        )
        assertEquals(
            RsStatus.ERR_NONZERO_RESERVED,
            BlockVerifier.verify(
                valid.copyOf().also {
                    it[StructSpec.HDR_OFF_DIGEST + 2] = 1
                }
            ).code
        )
        assertEquals(RsStatus.ERR_BAD_LENGTH, BlockVerifier.verify(valid, RsLimits(maxBytes = 64)).code)

        val digested = TestFixtures.buildSamplePeople(4, features = StructSpec.FEAT_CANONICAL_DIGEST)
        assertEquals(RsStatus.OK, BlockVerifier.verify(digested).code)
        assertEquals(
            RsStatus.ERR_DIGEST_MISMATCH,
            BlockVerifier.verify(
                digested.copyOf().also {
                    it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte()
                }
            ).code,
        )
    }

    @Test
    fun verifierRejectsInvalidRowDataAndOverlappingOwnership() {
        val valid = TestFixtures.buildSamplePeople(4, features = 0)
        val (shapes, _) = BlockVerifier.parseShapes(valid)
        val e0 = (LittleEndianOps.getU32(valid, StructSpec.HDR_OFF_ROOT_ANY + 8) * 8L).toInt()
        val actOff = shapes[0].fieldOffset("active")
        val boolErr = BlockVerifier.verify(valid.copyOf().also { it[e0 + actOff] = 2 })
        assertEquals(RsStatus.ERR_INVALID_BOOL, boolErr.code)
        assertEquals((e0 + actOff).toLong(), boolErr.byteOffset)

        val badPad = valid.copyOf().also { it[e0 + actOff + 1] = 0x55 }
        assertEquals(RsStatus.ERR_NONZERO_PADDING, BlockVerifier.verify(badPad).code)

        val emailOff = shapes[0].fieldOffset("email")
        val badPfx = valid.copyOf().also { it[e0 + emailOff + 4] = (it[e0 + emailOff + 4].toInt() xor 1).toByte() }
        assertEquals(RsStatus.ERR_PREFIX_MISMATCH, BlockVerifier.verify(badPfx).code)

        val nameOff = shapes[0].fieldOffset("name")
        val badUtf = valid.copyOf().also { it[e0 + nameOff + 4] = 0xFF.toByte() }
        assertEquals(RsStatus.ERR_INVALID_UTF8, BlockVerifier.verify(badUtf).code)

        val dupRef = valid.copyOf().also {
            val ref0 = LittleEndianOps.getI32(it, e0 + emailOff + 12)
            LittleEndianOps.putI32(it, e0 + shapes[0].rowSize + emailOff + 12, ref0)
        }
        assertEquals(RsStatus.ERR_OVERLAP_OWNERSHIP, BlockVerifier.verify(dupRef).code)
    }
}
