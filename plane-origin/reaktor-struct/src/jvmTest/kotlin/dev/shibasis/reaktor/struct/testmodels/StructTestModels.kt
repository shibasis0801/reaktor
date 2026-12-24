package dev.shibasis.reaktor.struct.testmodels

import dev.shibasis.reaktor.struct.InternedStruct
import dev.shibasis.reaktor.struct.Struct
import dev.shibasis.reaktor.struct.memory.Str16

/**
 * Immutable `data class : Struct` without `@JvmRecord` in source:
 * `reaktor-compiler-plugin` synthesizes `@JvmRecord` + `java.lang.Record` automatically on JVM.
 */
data class Person(
    val id: Long,
    val score: Double,
    val balance: Double,
    val age: Int,
    val level: Int,
    val active: Boolean,
    val name: String,
    val email: String,
) : Struct

/**
 * Mutable `data class : InternedStruct`:
 * The compiler plugin skips `@JvmRecord` here.
 * KSP generates `MutableAccountRef` and a record-backed `MutableAccountSnapshot`.
 */
data class MutableAccount(
    val id: Long,
    var balance: Double,
    var active: Boolean,
    val owner: String,
    val memo: String?,
) : InternedStruct

fun countAshaK(buf: ByteArray, elem0: Int, length: Int): Int {
    var hits = 0
    var off = elem0 + PersonSchema.OFF_NAME
    for (i in 0 until length) {
        if (Str16.eqConst(buf, off, "Asha K")) hits++
        off += PersonSchema.ROW_SIZE
    }
    return hits
}
