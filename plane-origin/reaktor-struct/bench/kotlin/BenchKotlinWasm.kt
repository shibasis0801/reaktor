@file:OptIn(kotlin.wasm.unsafe.UnsafeWasmMemoryApi::class)

package bench.web

import kotlin.wasm.unsafe.Pointer
import kotlin.wasm.unsafe.withScopedMemoryAllocator

private fun rsBuildWasm(base: Pointer, src: Array<PersonObj>): Long {
    val n = src.size
    for (k in 0 until RS_ROWS_OFF step 8) (base + k).storeLong(0L)
    val magic = "RKSTRUCT"
    for (k in 0 until 8) (base + k).storeByte(magic[k].code.toByte())
    (base + 24).storeInt(5)
    (base + 28).storeInt(1)
    (base + 32).storeInt(RS_ROWS_OFF ushr 3)
    (base + 40).storeInt(1)
    (base + RS_ARRAY_HDR).storeInt(n)
    (base + RS_ARRAY_HDR + 4).storeInt(n)

    var cur = ((RS_ROWS_OFF + n * RS_ROW_STRIDE) + 7) and -8
    var off = RS_ROWS_OFF
    for (i in 0 until n) {
        val p = src[i]
        (base + off + O_ID).storeLong(p.id)
        (base + off + O_SCORE).storeLong(p.score.toRawBits())
        (base + off + O_BALANCE).storeLong(p.balance.toRawBits())
        (base + off + O_AGE).storeInt(p.age)
        (base + off + O_LEVEL).storeInt(p.level)
        (base + off + O_ACTIVE).storeLong(if (p.active) 1L else 0L)

        val nm = p.name
        val nl = nm.length
        if (nl <= 12) {
            (base + off + O_NAME).storeLong(0L)
            (base + off + O_NAME + 8).storeLong(0L)
            (base + off + O_NAME).storeInt(nl)
            for (k in 0 until nl) (base + off + O_NAME + 4 + k).storeByte(nm[k].code.toByte())
        } else {
            val al = (nl + 7) and -8
            (base + off + O_NAME).storeInt(nl)
            for (k in 0 until 8) (base + off + O_NAME + 4 + k).storeByte(nm[k].code.toByte())
            (base + off + O_NAME + 12).storeInt(cur ushr 3)
            for (k in 0 until nl) (base + cur + k).storeByte(nm[k].code.toByte())
            for (k in nl until al) (base + cur + k).storeByte(0)
            cur += al
        }

        val em = p.email
        val el = em.length
        if (el <= 12) {
            (base + off + O_EMAIL).storeLong(0L)
            (base + off + O_EMAIL + 8).storeLong(0L)
            (base + off + O_EMAIL).storeInt(el)
            for (k in 0 until el) (base + off + O_EMAIL + 4 + k).storeByte(em[k].code.toByte())
        } else {
            val al = (el + 7) and -8
            (base + off + O_EMAIL).storeInt(el)
            for (k in 0 until 8) (base + off + O_EMAIL + 4 + k).storeByte(em[k].code.toByte())
            (base + off + O_EMAIL + 12).storeInt(cur ushr 3)
            for (k in 0 until el) (base + cur + k).storeByte(em[k].code.toByte())
            for (k in el until al) (base + cur + k).storeByte(0)
            cur += al
        }
        off += RS_ROW_STRIDE
    }
    (base + 16).storeLong(cur.toLong())
    return cur.toLong()
}

private fun rsVerifyWasm(base: Pointer, totalBytes: Int): Long {
    if (totalBytes < RS_ROWS_OFF) return 1L
    if (base.loadByte() != 'R'.code.toByte() || (base + 1).loadByte() != 'K'.code.toByte()) return 1L
    val n = (base + RS_ARRAY_HDR).loadInt()
    val rowsEnd = RS_ROWS_OFF + n * RS_ROW_STRIDE
    if (rowsEnd > totalBytes) return 1L
    val heapLo = (rowsEnd + 7) and -8
    var bad = 0L
    var off = RS_ROWS_OFF
    for (i in 0 until n) {
        if (((base + off + O_ACTIVE).loadLong() ushr 1) != 0L) bad = 1L
        val nl = (base + off + O_NAME).loadInt()
        if (nl > 12) {
            val at = (base + off + O_NAME + 12).loadInt() shl 3
            if (at < heapLo || at + nl > totalBytes || (base + off + O_NAME + 4).loadLong() != (base + at).loadLong()) bad = 1L
        }
        val el = (base + off + O_EMAIL).loadInt()
        if (el > 12) {
            val at = (base + off + O_EMAIL + 12).loadInt() shl 3
            if (at < heapLo || at + el > totalBytes || (base + off + O_EMAIL + 4).loadLong() != (base + at).loadLong()) bad = 1L
        }
        off += RS_ROW_STRIDE
    }
    return bad
}

@JsFun("() => (typeof globalThis.__BENCH_TARGET__ === 'string' ? globalThis.__BENCH_TARGET__ : 'wasm-kotlin')")
external fun getWasmTarget(): String

fun main() {
    val target = getWasmTarget()
    val sizes = intArrayOf(256, 20000)

    var k0 = 0L
    var k1 = 0L
    withScopedMemoryAllocator { alloc ->
        val kp = alloc.allocate(16)
        kp.storeLong(0L); (kp + 8).storeLong(0L)
        kp.storeInt(6)
        val ks = "Asha K"
        for (k in 0 until 6) (kp + 4 + k).storeByte(ks[k].code.toByte())
        k0 = kp.loadLong()
        k1 = (kp + 8).loadLong()
    }

    for (n in sizes) {
        val src = makePeople(n)
        val perm = makePerm(n)

        // 2. REAKTOR-STRUCT (Wasm linear memory Pointer — paper section 12-bindings.tex)
        withScopedMemoryAllocator { alloc ->
            val base = alloc.allocate(RS_ROWS_OFF + n * 144 + 4096)
            val rsBytes = rsBuildWasm(base, src)

            runBench(target, "reaktor-struct", "scan", n, rsBytes) {
                var s = 0.0
                var off = RS_ROWS_OFF
                for (i in 0 until n) {
                    s += Double.fromBits((base + off + O_SCORE).loadLong()) + (base + off + O_AGE).loadInt()
                    off += RS_ROW_STRIDE
                }
                scoreCheck(s)
            }
            runBench(target, "reaktor-struct", "filter", n, rsBytes) {
                var c = 0L
                var off = RS_ROWS_OFF
                for (i in 0 until n) {
                    if ((base + off + O_ACTIVE).loadByte() != 0.toByte() && (base + off + O_LEVEL).loadInt() > 5) c++
                    off += RS_ROW_STRIDE
                }
                c
            }
            runBench(target, "reaktor-struct", "random", n, rsBytes) {
                var c = 0L
                for (i in 0 until n) {
                    val off = RS_ROWS_OFF + perm[i] * RS_ROW_STRIDE
                    val id = (base + off + O_ID).loadLong()
                    val nl = (base + off + O_NAME).loadInt()
                    val el = (base + off + O_EMAIL).loadInt()
                    val e0 = if (el <= 12) {
                        (base + off + O_EMAIL + 4).loadByte().toInt() and 0xFF
                    } else {
                        (base + ((base + off + O_EMAIL + 12).loadInt() shl 3)).loadByte().toInt() and 0xFF
                    }
                    c += idMix(id) + nl + e0
                }
                c
            }
            runBench(target, "reaktor-struct", "name_eq", n, rsBytes) {
                var c = 0L
                var off = RS_ROWS_OFF
                for (i in 0 until n) {
                    if ((base + off + O_NAME).loadLong() == k0 && (base + off + O_NAME + 8).loadLong() == k1) c++
                    off += RS_ROW_STRIDE
                }
                c
            }
            runBench(target, "reaktor-struct", "verify", n, rsBytes) { rsVerifyWasm(base, rsBytes.toInt()) }
            runBench(target, "reaktor-struct", "wire_scan", n, rsBytes) {
                if (rsVerifyWasm(base, rsBytes.toInt()) != 0L) return@runBench 0L
                var s = 0.0
                var off = RS_ROWS_OFF
                for (i in 0 until n) {
                    s += Double.fromBits((base + off + O_SCORE).loadLong()) + (base + off + O_AGE).loadInt()
                    off += RS_ROW_STRIDE
                }
                scoreCheck(s)
            }
            runBench(target, "reaktor-struct", "build", n, rsBytes) { rsBuildWasm(base, src) }
            rsBuildWasm(base, src)
            runBench(target, "reaktor-struct", "update", n, rsBytes) {
                var off = RS_ROWS_OFF
                for (i in 0 until n) {
                    (base + off + O_AGE).storeInt((base + off + O_AGE).loadInt() + 1)
                    val ns = Double.fromBits((base + off + O_SCORE).loadLong()) + 0.5
                    (base + off + O_SCORE).storeLong(ns.toRawBits())
                    off += RS_ROW_STRIDE
                }
                n.toLong()
            }
        }

        runWebCommonFormats(target, n, src, perm)
    }
}
