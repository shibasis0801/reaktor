package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder

internal object TestFixtures {
    fun personShape(
        includePostal: Boolean = false,
        scoreF32: Boolean = false,
        ageOptional: Boolean = false,
    ): ShapeDef {
        val fields = mutableListOf(
            FieldDef("id", SlotKind.I64),
            FieldDef("score", if (scoreF32) SlotKind.F32 else SlotKind.F64),
            FieldDef("balance", SlotKind.F64),
            FieldDef("age", SlotKind.I32, presence = if (ageOptional) 1 else 0),
            FieldDef("level", SlotKind.I32),
            FieldDef("active", SlotKind.BOOL),
            FieldDef("name", SlotKind.STR),
            FieldDef("email", SlotKind.STR),
        )
        if (includePostal) fields.add(FieldDef("postal_code", SlotKind.STR))
        return ShapeDef("Person", fields = fields).also { it.finalizeLayout(emptyList()) }
    }

    fun buildSamplePeople(
        n: Int,
        features: Int = StructSpec.FEAT_CANONICAL_DIGEST,
        extraCap: Int = 0,
    ): ByteArray {
        val b = BlockBuilder(features)
        val sid = b.addShape(personShape())
        b.writeShapeTable()
        val s = b.shapes[sid - 1]
        val (e0, aref) = b.allocArray(n, s.rowSize, s.alignment, n + extraCap)
        b.setRootArray(SlotKind.STRUCT, sid, aref)
        for (i in 0 until n) {
            val row = e0 + i * s.rowSize
            b.putI64(row + s.fieldOffset("id"), 1000L + i)
            b.putF64(row + s.fieldOffset("score"), 10.5 + i)
            b.putF64(row + s.fieldOffset("balance"), 500.25 * i)
            b.putI32(row + s.fieldOffset("age"), 20 + (i % 40))
            b.putI32(row + s.fieldOffset("level"), i % 10)
            b.putByte(row + s.fieldOffset("active"), if (i % 3 != 0) 1 else 0)
            b.writeStr16(row + s.fieldOffset("name"), if (i % 2 == 0) "Asha K" else "Vikram")
            b.writeStr16(row + s.fieldOffset("email"), "repeated_user_address@example.com")
        }
        return b.finish()
    }
}
