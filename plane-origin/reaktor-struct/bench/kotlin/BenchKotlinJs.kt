package bench.web

import com.google.flatbuffers.kotlin.ByteArrayOps

private fun rsBuildBytes(buf: ByteArray, src: Array<PersonObj>): Long {
    val n = src.size
    for (k in 0 until RS_ROWS_OFF) buf[k] = 0
    val magic = "RKSTRUCT"
    for (k in 0 until 8) buf[k] = magic[k].code.toByte()
    ByteArrayOps.setInt(buf, 24, 5)
    ByteArrayOps.setInt(buf, 28, 1)
    ByteArrayOps.setInt(buf, 32, RS_ROWS_OFF ushr 3)
    ByteArrayOps.setInt(buf, 40, 1)
    ByteArrayOps.setInt(buf, RS_ARRAY_HDR, n)
    ByteArrayOps.setInt(buf, RS_ARRAY_HDR + 4, n)

    var cur = ((RS_ROWS_OFF + n * RS_ROW_STRIDE) + 7) and -8
    var off = RS_ROWS_OFF
    for (i in 0 until n) {
        val p = src[i]
        ByteArrayOps.setLong(buf, off + O_ID, p.id)
        ByteArrayOps.setDouble(buf, off + O_SCORE, p.score)
        ByteArrayOps.setDouble(buf, off + O_BALANCE, p.balance)
        ByteArrayOps.setInt(buf, off + O_AGE, p.age)
        ByteArrayOps.setInt(buf, off + O_LEVEL, p.level)
        ByteArrayOps.setLong(buf, off + O_ACTIVE, if (p.active) 1L else 0L)

        val nm = p.name; val nl = nm.length
        if (nl <= 12) {
            ByteArrayOps.setLong(buf, off + O_NAME, 0L)
            ByteArrayOps.setLong(buf, off + O_NAME + 8, 0L)
            ByteArrayOps.setInt(buf, off + O_NAME, nl)
            for (k in 0 until nl) buf[off + O_NAME + 4 + k] = nm[k].code.toByte()
        } else {
            val al = (nl + 7) and -8
            ByteArrayOps.setInt(buf, off + O_NAME, nl)
            for (k in 0 until 8) buf[off + O_NAME + 4 + k] = nm[k].code.toByte()
            ByteArrayOps.setInt(buf, off + O_NAME + 12, cur ushr 3)
            for (k in 0 until nl) buf[cur + k] = nm[k].code.toByte()
            for (k in nl until al) buf[cur + k] = 0
            cur += al
        }

        val em = p.email; val el = em.length
        if (el <= 12) {
            ByteArrayOps.setLong(buf, off + O_EMAIL, 0L)
            ByteArrayOps.setLong(buf, off + O_EMAIL + 8, 0L)
            ByteArrayOps.setInt(buf, off + O_EMAIL, el)
            for (k in 0 until el) buf[off + O_EMAIL + 4 + k] = em[k].code.toByte()
        } else {
            val al = (el + 7) and -8
            ByteArrayOps.setInt(buf, off + O_EMAIL, el)
            for (k in 0 until 8) buf[off + O_EMAIL + 4 + k] = em[k].code.toByte()
            ByteArrayOps.setInt(buf, off + O_EMAIL + 12, cur ushr 3)
            for (k in 0 until el) buf[cur + k] = em[k].code.toByte()
            for (k in el until al) buf[cur + k] = 0
            cur += al
        }
        off += RS_ROW_STRIDE
    }
    ByteArrayOps.setLong(buf, 16, cur.toLong())
    return cur.toLong()
}

private fun rsVerifyBytes(buf: ByteArray, totalBytes: Int): Long {
    if (totalBytes < RS_ROWS_OFF) return 1L
    if (buf[0] != 'R'.code.toByte() || buf[1] != 'K'.code.toByte()) return 1L
    val n = ByteArrayOps.getInt(buf, RS_ARRAY_HDR)
    val rowsEnd = RS_ROWS_OFF + n * RS_ROW_STRIDE
    if (rowsEnd > totalBytes) return 1L
    val heapLo = (rowsEnd + 7) and -8
    var bad = 0L
    var off = RS_ROWS_OFF
    for (i in 0 until n) {
        if ((ByteArrayOps.getLong(buf, off + O_ACTIVE) ushr 1) != 0L) bad = 1L
        val nl = ByteArrayOps.getInt(buf, off + O_NAME)
        if (nl > 12) {
            val at = ByteArrayOps.getInt(buf, off + O_NAME + 12) shl 3
            if (at < heapLo || at + nl > totalBytes || ByteArrayOps.getLong(buf, off + O_NAME + 4) != ByteArrayOps.getLong(buf, at)) bad = 1L
        }
        val el = ByteArrayOps.getInt(buf, off + O_EMAIL)
        if (el > 12) {
            val at = ByteArrayOps.getInt(buf, off + O_EMAIL + 12) shl 3
            if (at < heapLo || at + el > totalBytes || ByteArrayOps.getLong(buf, off + O_EMAIL + 4) != ByteArrayOps.getLong(buf, at)) bad = 1L
        }
        off += RS_ROW_STRIDE
    }
    return bad
}

fun main() {
    val target: String = js("(typeof globalThis.__BENCH_TARGET__ === 'string' ? globalThis.__BENCH_TARGET__ : 'browser-chrome-kotlinjs')") as String
    val sizes = intArrayOf(256, 20000)

    val kb = ByteArray(16)
    ByteArrayOps.setInt(kb, 0, 6)
    val ks = "Asha K"
    for (k in 0 until 6) kb[4 + k] = ks[k].code.toByte()
    val k0 = ByteArrayOps.getLong(kb, 0)
    val k1 = ByteArrayOps.getLong(kb, 8)

    for (n in sizes) {
        val src = makePeople(n)
        val perm = makePerm(n)

        // 2. REAKTOR-STRUCT (Kotlin/JS TypedArray views over backing ArrayBuffer)
        run {
            val buf = ByteArray(RS_ROWS_OFF + n * 144 + 4096)
            val rsBytes = rsBuildBytes(buf, src)
            val ab: dynamic = buf.asDynamic().buffer
            val f64: dynamic = js("new Float64Array(ab)")
            val i32: dynamic = js("new Int32Array(ab)")
            val u32: dynamic = js("new Uint32Array(ab)")
            val u8: dynamic = js("new Uint8Array(ab)")
            val kw0: Int = ByteArrayOps.getInt(kb, 0)
            val kw1: Int = ByteArrayOps.getInt(kb, 4)
            val kw2: Int = ByteArrayOps.getInt(kb, 8)
            val kw3: Int = ByteArrayOps.getInt(kb, 12)

            runBench(target, "reaktor-struct", "scan", n, rsBytes) {
                var s = 0.0
                var d = RS_ROWS_OFF ushr 3
                var w = RS_ROWS_OFF ushr 2
                for (i in 0 until n) {
                    s += (f64[d + 1] as Double) + (i32[w + 6] as Int)
                    d += 9; w += 18
                }
                scoreCheck(s)
            }
            runBench(target, "reaktor-struct", "filter", n, rsBytes) {
                var c = 0L
                var w = RS_ROWS_OFF ushr 2
                for (i in 0 until n) {
                    if (((u32[w + 8] as Int) and 0xFF) != 0 && (i32[w + 7] as Int) > 5) c++
                    w += 18
                }
                c
            }
            runBench(target, "reaktor-struct", "random", n, rsBytes) {
                var c = 0L
                val w0 = RS_ROWS_OFF ushr 2
                for (i in 0 until n) {
                    val idx = perm[i]
                    val w = w0 + idx * 18
                    val lo = (u32[w] as Int)
                    val hi = (u32[w + 1] as Int)
                    val nl = (u32[w + 10] as Int)
                    val el = (u32[w + 14] as Int)
                    val e0 = if (el <= 12) (u8[RS_ROWS_OFF + idx * 72 + 60] as Int) else (u8[(u32[w + 17] as Int) * 8] as Int)
                    c += ((lo xor hi) and 0xFFFF).toLong() + nl.toLong() + e0.toLong()
                }
                c
            }
            runBench(target, "reaktor-struct", "name_eq", n, rsBytes) {
                var c = 0L
                var w = RS_ROWS_OFF ushr 2
                for (i in 0 until n) {
                    if ((i32[w + 10] as Int) == kw0 && (i32[w + 11] as Int) == kw1 && (i32[w + 12] as Int) == kw2 && (i32[w + 13] as Int) == kw3) c++
                    w += 18
                }
                c
            }
            runBench(target, "reaktor-struct", "verify", n, rsBytes) { rsVerifyBytes(buf, rsBytes.toInt()) }
            runBench(target, "reaktor-struct", "wire_scan", n, rsBytes) {
                if (rsVerifyBytes(buf, rsBytes.toInt()) != 0L) return@runBench 0L
                var s = 0.0
                var d = RS_ROWS_OFF ushr 3
                var w = RS_ROWS_OFF ushr 2
                for (i in 0 until n) {
                    s += (f64[d + 1] as Double) + (i32[w + 6] as Int)
                    d += 9; w += 18
                }
                scoreCheck(s)
            }
            runBench(target, "reaktor-struct", "build", n, rsBytes) { rsBuildBytes(buf, src) }
            rsBuildBytes(buf, src)
            runBench(target, "reaktor-struct", "update", n, rsBytes) {
                var d = RS_ROWS_OFF ushr 3
                var w = RS_ROWS_OFF ushr 2
                for (i in 0 until n) {
                    i32[w + 6] = (i32[w + 6] as Int) + 1
                    f64[d + 1] = (f64[d + 1] as Double) + 0.5
                    d += 9; w += 18
                }
                n.toLong()
            }
        }

        runWebCommonFormats(target, n, src, perm)
    }
}
