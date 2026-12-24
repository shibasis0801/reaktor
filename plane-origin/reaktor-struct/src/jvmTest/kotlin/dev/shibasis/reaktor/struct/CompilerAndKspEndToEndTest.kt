package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.struct.crypto.Sha256
import dev.shibasis.reaktor.struct.memory.FfmBlockView
import dev.shibasis.reaktor.struct.memory.MappedBlock
import dev.shibasis.reaktor.struct.testmodels.MutableAccount
import dev.shibasis.reaktor.struct.testmodels.MutableAccountArrayView
import dev.shibasis.reaktor.struct.testmodels.MutableAccountCodec
import dev.shibasis.reaktor.struct.testmodels.MutableAccountFfmArrayView
import dev.shibasis.reaktor.struct.testmodels.MutableAccountSchema
import dev.shibasis.reaktor.struct.testmodels.MutableAccountSnapshot
import dev.shibasis.reaktor.struct.testmodels.Person
import dev.shibasis.reaktor.struct.testmodels.PersonArrayView
import dev.shibasis.reaktor.struct.testmodels.PersonCodec
import dev.shibasis.reaktor.struct.testmodels.PersonFfmArrayView
import dev.shibasis.reaktor.struct.testmodels.PersonSchema
import dev.shibasis.reaktor.struct.testmodels.countAshaK
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompilerAndKspEndToEndTest {
    @Test
    fun kspAndIrAgreeWithNativeLayoutOracle() {
        val codec = Struct.codec<Person>()
        val shape = codec.schema
        assertEquals(0x4b1e58203952e031L, PersonSchema.FINGERPRINT)
        assertEquals(PersonSchema.FINGERPRINT, codec.fingerprint)
        assertEquals(PersonSchema.ROW_SIZE, shape.rowSize)
        assertEquals(PersonSchema.ALIGNMENT, shape.alignment)
        assertEquals(PersonSchema.OFF_NAME, shape.fieldOffset("name"))
        assertEquals(PersonSchema.OFF_BALANCE, shape.fieldOffset("balance"))
        val person = Person(1L, 5.0, 9.0, 24, 3, true, "Abc", "abc@example.org")
        assertEquals(person, codec.decode(PersonCodec.encodeOne(person)))
    }

    @Test
    fun k2PluginSynthesizesJvmRecordOnImmutableStruct() {
        val cls = Person::class.java
        assertTrue(cls.isRecord, "Immutable @Struct data class Person MUST be a real JVM Record!")
        assertEquals<Class<*>>(Record::class.java, cls.superclass)
        assertEquals(
            listOf("id", "score", "balance", "age", "level", "active", "name", "email"),
            cls.recordComponents.map { it.name },
        )
        val p = Person(42L, 99.5, 1234.56, 30, 7, true, "Asha K", "asha42@example.com")
        assertEquals(99.5, cls.getMethod("score").invoke(p) as Double, 1e-12)
    }

    @Test
    fun k2PluginSkipsMutableStructAndKspEmitsJvmRecordSnapshot() {
        assertFalse(MutableAccount::class.java.isRecord, "Mutable @Struct must NOT be forced into a JVM Record")
        assertTrue(
            MutableAccountSnapshot::class.java.isRecord,
            "KSP2-generated MutableAccountSnapshot MUST be a JVM Record",
        )
        assertEquals(
            listOf("id", "balance", "active", "owner", "memo"),
            MutableAccountSnapshot::class.java.recordComponents.map { it.name },
        )
    }

    @Test
    fun k2IrLowersStr16EqConstToEqWords() {
        val classBytes = Class.forName("dev.shibasis.reaktor.struct.testmodels.StructTestModelsKt")
            .getResourceAsStream("StructTestModelsKt.class")!!
            .readBytes()
        val utf8 = String(classBytes, Charsets.ISO_8859_1)
        assertTrue("eqWords" in utf8, "Expected reaktor-compiler-plugin to lower Str16.eqConst -> Str16.eqWords")
        assertFalse("eqConst" in utf8, "Expected Str16.eqConst to be eliminated by K2 IR lowering")

        val list = listOf(
            Person(1L, 10.0, 100.0, 22, 1, true, "Asha K", "asha1@example.com"),
            Person(2L, 20.0, 200.0, 25, 2, false, "Ravi M", "ravi2@example.com"),
            Person(3L, 30.0, 300.0, 28, 3, true, "Asha K", "asha3@example.com"),
        )
        val block = PersonCodec.encodeList(list)
        val arr = PersonArrayView.fromVerifiedBlock(block)
        assertEquals(2, countAshaK(arr.data, arr.elem0, arr.length))
    }

    @Test
    fun kspGeneratedCodecsAndViewsWorkZeroCopyAndWithFfm() {
        val people = listOf(
            Person(1001L, 88.25, 5000.50, 29, 4, true, "Asha K", "asha1001@example.com"),
            Person(1002L, 71.75, 250.00, 41, 9, false, "Vikram S", "vikram1002@example.com"),
        )
        val block = PersonCodec.encodeList(people)
        assertTrue(BlockVerifier.verify(block).ok)

        val arr = PersonArrayView.fromVerifiedBlock(block)
        assertEquals(2, arr.length)
        assertEquals(1001L, arr.idAt(0))
        assertEquals(88.25, arr.scoreAt(0), 1e-12)
        assertEquals("Asha K", arr.nameAt(0))
        assertEquals("vikram1002@example.com", arr[1].email)
        assertEquals(people[0], arr[0].toSnapshot())
        assertEquals(people[1], arr[1].toSnapshot())

        val ffm = FfmBlockView.ofHeap(block)
        assertEquals(88.25, ffm.getF64((arr.elem0 + PersonSchema.OFF_SCORE).toLong()), 1e-12)
        assertEquals(71.75, ffm.getF64((arr.elem0 + PersonSchema.ROW_SIZE + PersonSchema.OFF_SCORE).toLong()), 1e-12)

        val accounts = listOf(
            MutableAccount(7L, 100.0, true, "shared-long-owner-identifier-for-intern-pool", "initial-note"),
            MutableAccount(8L, 250.0, false, "shared-long-owner-identifier-for-intern-pool", null),
        )
        val accBlock = MutableAccountCodec.encodeList(accounts)
        assertTrue(BlockVerifier.verify(accBlock).ok)
        val accArr = MutableAccountArrayView.fromVerifiedBlock(accBlock)
        assertEquals("initial-note", accArr[0].memo)
        assertNull(accArr[1].memo)
        assertFalse(accArr[1].hasMemo())

        val ref0 = accArr.refAt(0)
        ref0.setBalance(999.25)
        ref0.setActive(false)
        val snap0 = ref0.toSnapshot()
        assertEquals(999.25, snap0.balance, 1e-12)
        assertFalse(snap0.active)
        assertEquals("shared-long-owner-identifier-for-intern-pool", snap0.owner)
    }

    @Test
    fun kspPolyglotTargetsMatchEveryIrOffset() {
        fun source(path: String) = assertNotNull(javaClass.classLoader.getResource("polyglot/$path")).readText()
        val cpp = source("cpp/Person.rstruct.hpp")
        val swift = source("swift/Person.rstruct.swift")
        val ts = source("ts/Person.rstruct.ts")
        val js = source("hermes/Person.shermes.js")
        val cs = source("csharp/Person.rstruct.cs")
        val py = source("python/person_rs_ext.c")
        val stub = source("python/person_rs_ext.pyi")
        val codec = Struct.codec<Person>()
        val size = codec.schema.rowSize
        val hex = "0x" + codec.fingerprint.toULong().toString(16)
        assertTrue("ROW_SIZE = $size;" in cpp && "FINGERPRINT = ${hex}ULL;" in cpp)
        assertTrue("rowSize: Int = $size" in swift && "fingerprint: UInt64 = $hex" in swift)
        assertTrue("rowSize: $size," in ts && "fingerprintHex: \"$hex\"" in ts)
        assertTrue("PERSON_ROW_SIZE: number = $size;" in js)
        assertTrue("RowSize = $size;" in cs && "Fingerprint = ${hex}UL;" in cs)
        assertTrue("RS_PERSON_ROW_SIZE ${size}u" in py)
        assertTrue("ROW_SIZE: int = $size" in stub && "FINGERPRINT: int = $hex" in stub)
        val names = Person::class.java.recordComponents.map { it.name }
        for (name in names) {
            val offset = codec.schema.fieldOffset(name)
            val key = name.uppercase()
            val title = name.replaceFirstChar { it.uppercase() }
            assertTrue("OFF_$key = $offset;" in cpp)
            assertTrue("off$title: Int = $offset\n" in swift)
            assertTrue("$name: $offset," in ts)
            assertTrue("PERSON_OFF_$key: number = $offset;" in js)
            assertTrue("RS_PERSON_OFF_$key ${offset}u" in py)
        }
        val offsets = Regex("""_rowOff [+] ([0-9]+)""").findAll(cs).map { it.groupValues[1].toInt() }
        assertEquals(names.map { codec.schema.fieldOffset(it) }, offsets.toList())
    }

    @Test
    fun kspGeneratedFfmViewsOperateOverMappedBlockWithHardwareDigestParity() {
        val people = listOf(
            Person(1001L, 88.25, 5000.50, 29, 4, true, "Asha K", "asha1001@example.com"),
            Person(1002L, 71.75, 250.00, 41, 9, false, "Vikram S", "vikram1002@example.com"),
        )
        val block = PersonCodec.encodeList(people)
        assertTrue(BlockVerifier.verify(block).ok)

        val tempDir = Files.createTempDirectory("rstruct-ffm-test")
        try {
            val file = tempDir.resolve("people.rstruct")
            Files.write(file, block)

            val expectedDigest = Sha256.blockDigest128(block)
            val mapped = MappedBlock.openReadOnly(file, verifyDigest = true)
            mapped.use { mb ->
                assertFalse(mb.isClosed)
                assertContentEquals(expectedDigest, mb.view.computeBlockDigest128())
                assertContentEquals(expectedDigest, mb.view.digest128Bytes())

                val ffmArr = PersonFfmArrayView.fromMapped(mb)
                assertEquals(2, ffmArr.length)
                assertEquals(1001L, ffmArr.idAt(0))
                assertEquals(88.25, ffmArr.scoreAt(0), 1e-12)
                assertEquals("Asha K", ffmArr.nameAt(0))
                assertEquals("vikram1002@example.com", ffmArr.emailAt(1))
                assertTrue(ffmArr.eqNameUtf8At(0, "Asha K".encodeToByteArray()))
                assertFalse(ffmArr.eqNameUtf8At(0, "Vikram S".encodeToByteArray()))
                assertTrue(ffmArr.eqEmailUtf8At(1, "vikram1002@example.com".encodeToByteArray()))
                assertFalse(ffmArr.eqEmailUtf8At(1, "vikram1002@example.org".encodeToByteArray()))
                assertTrue(ffmArr.compareNameUtf8At(0, "Vikram S".encodeToByteArray()) < 0)
                assertTrue(ffmArr.compareEmailUtf8At(1, "asha1001@example.com".encodeToByteArray()) > 0)
                assertEquals(people[0], ffmArr[0].toSnapshot())
                assertEquals(people[1], ffmArr[1].toSnapshot())
            }
            assertTrue(mapped.isClosed)
            mapped.close() // idempotent

            assertMappedAccountStrings(tempDir)

            // Flip one byte in the body and confirm MappedBlock rejects via ERR_DIGEST_MISMATCH.
            val corrupted = block.copyOf()
            corrupted[corrupted.lastIndex] = (corrupted[corrupted.lastIndex].toInt() xor 0x01).toByte()
            val badFile = tempDir.resolve("corrupted.rstruct")
            Files.write(badFile, corrupted)
            val ex = assertFailsWith<IllegalArgumentException> {
                MappedBlock.openReadOnly(badFile, verifyDigest = true)
            }
            assertTrue("ERR_DIGEST_MISMATCH" in (ex.message ?: ""), "Unexpected error: ${ex.message}")
        } finally {
            Files.walk(tempDir).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }

    private fun assertMappedAccountStrings(tempDir: Path) {
        val accounts = listOf(
            MutableAccount(7L, 100.0, true, "shared-long-owner-identifier-for-intern-pool", "initial-note"),
            MutableAccount(8L, 250.0, false, "shared-long-owner-identifier-for-intern-pool", null),
        )
        val accFile = tempDir.resolve("accounts.rstruct")
        Files.write(accFile, MutableAccountCodec.encodeList(accounts))
        MappedBlock.openReadOnly(accFile).use { mb ->
            val arr = MutableAccountFfmArrayView.fromMapped(mb)
            assertTrue(arr[0].hasMemo())
            assertEquals("initial-note", arr[0].memo)
            assertTrue(arr[0].eqMemoUtf8("initial-note".encodeToByteArray()))
            assertFalse(arr[1].hasMemo())
            assertNull(arr[1].memo)
            assertFalse(arr[1].eqMemoUtf8("initial-note".encodeToByteArray()))
            assertTrue(arr.eqOwnerUtf8At(0, "shared-long-owner-identifier-for-intern-pool".encodeToByteArray()))
            assertTrue(arr.eqOwnerUtf8At(1, "shared-long-owner-identifier-for-intern-pool".encodeToByteArray()))
            // Zero-copy startsWithStr16Ascii & startsWithStr16Utf8 on inline & out-of-line Str16 slots
            val ownerSlot =
                MutableAccountFfmArrayView.fromMapped(mb)[0].baseOffset + MutableAccountSchema.OFF_OWNER.toLong()
            val memoSlot =
                MutableAccountFfmArrayView.fromMapped(mb)[0].baseOffset + MutableAccountSchema.OFF_MEMO.toLong()
            assertTrue(mb.view.startsWithStr16Ascii(ownerSlot, ""))
            assertTrue(mb.view.startsWithStr16Ascii(ownerSlot, "shared"))
            assertTrue(mb.view.startsWithStr16Ascii(ownerSlot, "shared-l"))
            assertTrue(mb.view.startsWithStr16Ascii(ownerSlot, "shared-long-owner-identifier"))
            assertTrue(mb.view.startsWithStr16Ascii(ownerSlot, "shared-long-owner-identifier-for-intern-pool"))
            assertFalse(mb.view.startsWithStr16Ascii(ownerSlot, "shared-long-owner-identifier-for-intern-pool!"))
            assertFalse(mb.view.startsWithStr16Ascii(ownerSlot, "shared-X"))
            assertTrue(mb.view.startsWithStr16Ascii(memoSlot, "initial"))
            assertTrue(mb.view.startsWithStr16Ascii(memoSlot, "initial-note"))
            assertFalse(mb.view.startsWithStr16Ascii(memoSlot, "initial-notX"))
            assertTrue(mb.view.startsWithStr16Utf8(ownerSlot, "shared-long-owner".encodeToByteArray()))
            assertFalse(mb.view.startsWithStr16Utf8(ownerSlot, "shared-short".encodeToByteArray()))
        }
    }
}
