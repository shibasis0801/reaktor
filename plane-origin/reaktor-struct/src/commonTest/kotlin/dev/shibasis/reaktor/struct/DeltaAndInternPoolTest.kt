package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.delta.DeltaPatchEntry
import dev.shibasis.reaktor.struct.delta.RsDelta
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.memory.Str16
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockCompactor
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeltaAndInternPoolTest {

    @Test
    fun internPoolAndDeltaPatchWorkEndToEnd() {
        val normal = TestFixtures.buildSamplePeople(60, StructSpec.FEAT_CANONICAL_DIGEST)
        val interned = TestFixtures.buildSamplePeople(
            60,
            StructSpec.FEAT_CANONICAL_DIGEST or StructSpec.FEAT_STRING_INTERN_POOL
        )
        assertEquals(RsStatus.OK, BlockVerifier.verify(interned).code)
        assertTrue(interned.size + 1800 < normal.size)

        val (compact, _) = BlockCompactor.compact(TestFixtures.buildSamplePeople(10, StructSpec.FEAT_CANONICAL_DIGEST))
        val target = compact!!.copyOf()
        val (sh, _) = BlockVerifier.parseShapes(target)
        val e0 = (LittleEndianOps.getU32(target, StructSpec.HDR_OFF_ROOT_ANY + 8) * 8L).toInt()
        val patchOff = e0 + sh[0].fieldOffset("score")
        val after = target.copyOf().also { LittleEndianOps.putF64(it, patchOff, 777.5) }
        val delta = RsDelta(
            baseDigest = Sha256.blockDigest128(target),
            newDigest = Sha256.blockDigest128(after),
            patches = listOf(
                DeltaPatchEntry(
                    patchOff ushr 3,
                    ByteArray(8).also {
                        LittleEndianOps.putF64(it, 0, 777.5)
                    }
                )
            ),
        )
        val (decoded, derr) = RsDelta.decode(delta.encode())
        assertEquals(RsStatus.OK, derr.code)
        assertEquals(RsStatus.OK, decoded!!.applyInPlace(target).code)
        assertEquals(RsStatus.OK, BlockVerifier.verify(target).code)
        assertEquals(777.5, LittleEndianOps.getF64(target, patchOff))
    }

    @Test
    fun str16ConstEqWorksAcrossTargets() {
        val img = TestFixtures.buildSamplePeople(8, StructSpec.FEAT_CANONICAL_DIGEST)
        val (sh, _) = BlockVerifier.parseShapes(img)
        val e0 = (LittleEndianOps.getU32(img, StructSpec.HDR_OFF_ROOT_ANY + 8) * 8L).toInt()
        val nameOff = sh[0].fieldOffset("name")
        var matches = 0
        for (i in 0 until 8) {
            if (Str16.eqConst(img, e0 + i * sh[0].rowSize + nameOff, "Asha K")) matches++
        }
        assertEquals(4, matches)
    }
}
