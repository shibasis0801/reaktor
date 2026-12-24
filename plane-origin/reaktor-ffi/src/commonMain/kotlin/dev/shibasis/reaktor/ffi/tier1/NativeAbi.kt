package dev.shibasis.reaktor.ffi.tier1

/** Pin both the source contract and the compiler's actual C layouts before creating a runtime. */
internal object NativeAbi {
    const val HEADER_SHA256 = "db2599ccdafe2fb8d53950389801c3fbe17878f4334155ea237be4e235f67659"
    const val MAX_LEAF_BYTES = 4096

    fun verify(pointerBytes: Int, identity: (Int) -> Int) {
        require(pointerBytes == 4 || pointerBytes == 8)
        repeat(8) { word ->
            val expected = HEADER_SHA256.substring(word * 8, word * 8 + 8).toUInt(16).toInt()
            check(identity(word) == expected) { "RFFI header mismatch" }
        }
        check(identity(8) == 2) { "RFFI ABI version mismatch" }
        val expectedLayout = pointerBytes or ((pointerBytes + 8) shl 8) or
            ((pointerBytes * 3 + 8) shl 16) or (24 shl 24)
        check(identity(9) == expectedLayout) { "RFFI native layout mismatch" }
    }
}
