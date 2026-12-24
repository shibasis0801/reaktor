package dev.shibasis.reaktor.struct.parity

import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import dev.shibasis.reaktor.struct.wire.BlockCompactor
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import java.io.File

/**
 * JVM Parity CLI mirroring `src/commonTest/cpp/ParityCli.cpp` command-for-command.
 */
object KmmParityMain {
    private class XorShift32(var s: Int) {
        fun next(): Long {
            var x = s
            x = x xor (x shl 13)
            x = x xor (x ushr 17)
            x = x xor (x shl 5)
            s = x
            return x.toLong() and 0xFFFFFFFFL
        }
    }

    private val FIRST_NAMES = arrayOf(
        "Asha", "Ravi", "Meera", "Kabir", "Ananya", "Vikram", "Ishaan", "Priya",
        "Arjun", "Devika", "Rohan", "Sanjana", "Nikhil", "Tara", "Yusuf", "Zoya",
    )

    private fun personShape(): ShapeDef = ShapeDef(
        name = "Person",
        fields = mutableListOf(
            FieldDef("id", SlotKind.I64),
            FieldDef("score", SlotKind.F64),
            FieldDef("balance", SlotKind.F64),
            FieldDef("age", SlotKind.I32),
            FieldDef("level", SlotKind.I32),
            FieldDef("active", SlotKind.BOOL),
            FieldDef("name", SlotKind.STR),
            FieldDef("email", SlotKind.STR),
        ),
    ).also { it.finalizeLayout(emptyList()) }

    fun buildPersonList(n: Int, features: Int): ByteArray {
        val b = BlockBuilder(features, 128 + n * 128)
        val sid = b.addShape(personShape())
        b.writeShapeTable()
        val s = b.shapes[sid - 1]
        val oId = s.fieldOffset("id")
        val oScore = s.fieldOffset("score")
        val oBal = s.fieldOffset("balance")
        val oAge = s.fieldOffset("age")
        val oLvl = s.fieldOffset("level")
        val oAct = s.fieldOffset("active")
        val oName = s.fieldOffset("name")
        val oEmail = s.fieldOffset("email")

        val (elem0, aref) = b.allocArray(n, s.rowSize, s.alignment, n)
        b.setRootArray(SlotKind.STRUCT, sid, aref)

        val rng = XorShift32(42)
        for (i in 0 until n) {
            val r1 = rng.next()
            val r2 = rng.next()
            val r3 = rng.next()
            val r4 = rng.next()
            val id = 1_000_000_000_000L + i.toLong() * 7919L
            val score = (r1 % 100000L).toDouble() / 1000.0
            val balance = (r2 % 10000000L).toDouble() / 100.0
            val age = 18 + (r3 % 63L).toInt()
            val level = ((r3 ushr 8) % 10L).toInt()
            val active: Byte = if (((r3 ushr 16) % 10L) < 7L) 1 else 0
            val first = FIRST_NAMES[(r4 and 15L).toInt()]
            val name = if (((r4 ushr 4) and 3L) != 0L) {
                "$first ${('A'.code + ((r4 ushr 6) % 26L).toInt()).toChar()}"
            } else {
                first
            }
            val lower = first[0].lowercaseChar() + first.substring(1)
            val email = "$lower${(r4 ushr 12) % 100000L}@example.com"

            val row = elem0 + i * s.rowSize
            b.putI64(row + oId, id)
            b.putF64(row + oScore, score)
            b.putF64(row + oBal, balance)
            b.putI32(row + oAge, age)
            b.putI32(row + oLvl, level)
            b.putByte(row + oAct, active)
            b.writeStr16(row + oName, name)
            b.writeStr16(row + oEmail, email)
        }
        return b.finish()
    }

    fun buildOptionalMapFixture(): ByteArray {
        val b = BlockBuilder(StructSpec.FEAT_CANONICAL_DIGEST, 1024)
        val inner = ShapeDef(
            name = "Tag",
            fields = mutableListOf(FieldDef("code", SlotKind.I32), FieldDef("label", SlotKind.STR)),
        ).also { it.finalizeLayout(emptyList()) }
        val tagId = b.addShape(inner)

        val outer = ShapeDef(
            name = "Node",
            fields = mutableListOf(
                FieldDef("id", SlotKind.I64),
                FieldDef("note", SlotKind.STR, presence = 1),
                FieldDef("score", SlotKind.F64, presence = 2),
                FieldDef("tag", SlotKind.STRUCT, aux = tagId),
                FieldDef("meta", SlotKind.MAP, elemKind = SlotKind.I64),
            ),
        ).also { it.finalizeLayout(b.shapes) }
        val nodeId = b.addShape(outer)
        b.writeShapeTable()

        val s = b.shapes[nodeId - 1]
        val t = b.shapes[tagId - 1]
        val row = b.allocHeap(s.rowSize, s.alignment)
        b.setRootRef(nodeId, row ushr 3)

        b.putI64(row + s.fieldOffset("id"), 9876543210L)
        b.putByte(row + s.presenceOffset, 0x01)
        b.writeStr16(row + s.fieldOffset("note"), "hello-dual-core-parity-long-string!")

        val tagOff = row + s.fieldOffset("tag")
        b.putI32(tagOff + t.fieldOffset("code"), 77)
        b.writeStr16(tagOff + t.fieldOffset("label"), "alpha")

        val (me0, mref) = b.allocArray(2, 24, 8, 2)
        b.putI32(row + s.fieldOffset("meta"), mref)
        b.writeStr16(me0, "latency_nanos_p99")
        b.putI64(me0 + 16, 1530L)
        b.writeStr16(me0 + 24, "tokens")
        b.putI64(me0 + 24 + 16, 42000L)

        return b.finish()
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty()) error("Usage: build-person|build-complex|verify|verify-list|compact")
        when (args[0]) {
            "build-person" -> {
                val img = buildPersonList(args[1].toInt(), args[2].toInt())
                File(args[3]).writeBytes(img)
                println("${img.size},${Sha256.hex(img)}")
            }

            "build-complex" -> {
                val img = buildOptionalMapFixture()
                File(args[1]).writeBytes(img)
                println("${img.size},${Sha256.hex(img)}")
            }

            "verify" -> {
                val img = File(args[1]).readBytes()
                val err = BlockVerifier.verify(img)
                println("${err.code.code},${err.code.name},${err.byteOffset},${err.fieldName}")
            }

            "verify-list" -> print(verifyList(File(args[1])))

            "compact" -> {
                val img = File(args[1]).readBytes()
                val (out, err) = BlockCompactor.compact(img)
                if (!err.ok || out == null) error("compact failed: ${err.code}")
                File(args[2]).writeBytes(out)
                println("${out.size},${Sha256.hex(out)}")
            }

            else -> error("Unknown cmd: ${args[0]}")
        }
    }

    private fun verifyList(file: File): String {
        val out = StringBuilder()
        for (line in file.readLines()) {
            if (line.isBlank()) continue
            val img = File(line).readBytes()
            val err = BlockVerifier.verify(img)
            out.append(line).append('|')
                .append(err.code.code).append(',')
                .append(err.code.name).append(',')
                .append(err.byteOffset).append('\n')
        }
        return out.toString()
    }
}
