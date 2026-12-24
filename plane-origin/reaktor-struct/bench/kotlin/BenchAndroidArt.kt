package bench

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

private fun buildRsDirectBuffer(bb: ByteBuffer, src: Array<PersonObj>): Long {
    val n = src.size
    for (i in 0 until RS_ROWS_OFF step 8) bb.putLong(i, 0L)
    val magic = "RKSTRUCT".toByteArray(StandardCharsets.US_ASCII)
    for (k in 0 until 8) bb.put(k, magic[k])
    bb.putInt(24, 5)
    bb.putInt(28, 1)
    bb.putInt(32, RS_ROWS_OFF ushr 3)
    bb.putInt(40, 1)
    bb.putInt(RS_ARRAY_HDR, n)
    bb.putInt(RS_ARRAY_HDR + 4, n)

    var cur = ((RS_ROWS_OFF + n * RS_ROW_STRIDE) + 7) and -8
    var off = RS_ROWS_OFF
    for (i in 0 until n) {
        val p = src[i]
        bb.putLong(off + O_ID, p.id)
        bb.putDouble(off + O_SCORE, p.score)
        bb.putDouble(off + O_BALANCE, p.balance)
        bb.putInt(off + O_AGE, p.age)
        bb.putInt(off + O_LEVEL, p.level)
        bb.putLong(off + O_ACTIVE, if (p.active) 1L else 0L)

        // name
        val nm = p.name
        val nl = nm.length
        if (nl <= 12) {
            bb.putLong(off + O_NAME, 0L)
            bb.putLong(off + O_NAME + 8, 0L)
            bb.putInt(off + O_NAME, nl)
            for (k in 0 until nl) bb.put(off + O_NAME + 4 + k, nm[k].code.toByte())
        } else {
            val al = (nl + 7) and -8
            bb.putInt(off + O_NAME, nl)
            for (k in 0 until 8) bb.put(off + O_NAME + 4 + k, nm[k].code.toByte())
            bb.putInt(off + O_NAME + 12, cur ushr 3)
            for (k in 0 until nl) bb.put(cur + k, nm[k].code.toByte())
            for (k in nl until al) bb.put(cur + k, 0)
            cur += al
        }

        // email
        val em = p.email
        val el = em.length
        if (el <= 12) {
            bb.putLong(off + O_EMAIL, 0L)
            bb.putLong(off + O_EMAIL + 8, 0L)
            bb.putInt(off + O_EMAIL, el)
            for (k in 0 until el) bb.put(off + O_EMAIL + 4 + k, em[k].code.toByte())
        } else {
            val al = (el + 7) and -8
            bb.putInt(off + O_EMAIL, el)
            for (k in 0 until 8) bb.put(off + O_EMAIL + 4 + k, em[k].code.toByte())
            bb.putInt(off + O_EMAIL + 12, cur ushr 3)
            for (k in 0 until el) bb.put(cur + k, em[k].code.toByte())
            for (k in el until al) bb.put(cur + k, 0)
            cur += al
        }
        off += RS_ROW_STRIDE
    }
    bb.putLong(16, cur.toLong())
    return cur.toLong()
}

private fun verifyRsDirectBuffer(bb: ByteBuffer, totalBytes: Int): Long {
    if (totalBytes < RS_ROWS_OFF) return 1L
    if (bb.get(0) != 'R'.code.toByte() || bb.get(1) != 'K'.code.toByte()) return 1L
    val n = bb.getInt(RS_ARRAY_HDR)
    val rowsEnd = RS_ROWS_OFF + n * RS_ROW_STRIDE
    if (rowsEnd > totalBytes) return 1L
    val heapLo = (rowsEnd + 7) and -8
    var bad = 0L
    var off = RS_ROWS_OFF
    for (i in 0 until n) {
        if ((bb.getLong(off + O_ACTIVE) ushr 1) != 0L) bad = 1L
        val nl = bb.getInt(off + O_NAME)
        if (nl > 12) {
            val at = bb.getInt(off + O_NAME + 12) shl 3
            if (at < heapLo || at + nl > totalBytes || bb.getLong(off + O_NAME + 4) != bb.getLong(at)) bad = 1L
        }
        val el = bb.getInt(off + O_EMAIL)
        if (el > 12) {
            val at = bb.getInt(off + O_EMAIL + 12) shl 3
            if (at < heapLo || at + el > totalBytes || bb.getLong(off + O_EMAIL + 4) != bb.getLong(at)) bad = 1L
        }
        off += RS_ROW_STRIDE
    }
    return bad
}

fun main(args: Array<String>) {
    val target = if (args.isNotEmpty()) args[0] else "android-art"
    val sizes = if (args.size > 1) args.drop(1).map { it.toInt() } else listOf(256, 20000, 200000)
    val warmupMs = 500L

    val keyBb = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
    keyBb.putInt(0, 6)
    val keyBytes = "Asha K".toByteArray(StandardCharsets.US_ASCII)
    for (k in 0 until 6) keyBb.put(4 + k, keyBytes[k])
    val k0 = keyBb.getLong(0)
    val k1 = keyBb.getLong(8)

    for (n in sizes) {
        val src = makePeople(n)
        val perm = makePerm(n)

        // 2. REAKTOR-STRUCT (Android ART direct ByteBuffer, LITTLE_ENDIAN per paper 12-bindings.tex)
        run {
            val bb = ByteBuffer.allocateDirect(RS_ROWS_OFF + n * 144 + 4096).order(ByteOrder.LITTLE_ENDIAN)
            val rsBytes = buildRsDirectBuffer(bb, src)

            runBench(target, "reaktor-struct", "scan", n, rsBytes, warmupMs) {
                var s = 0.0
                var off = RS_ROWS_OFF
                for (i in 0 until n) {
                    s += bb.getDouble(off + O_SCORE) + bb.getInt(off + O_AGE)
                    off += RS_ROW_STRIDE
                }
                scoreCheck(s)
            }
            runBench(target, "reaktor-struct", "filter", n, rsBytes, warmupMs) {
                var c = 0L
                var off = RS_ROWS_OFF
                for (i in 0 until n) {
                    if (bb.get(off + O_ACTIVE) != 0.toByte() && bb.getInt(off + O_LEVEL) > 5) c++
                    off += RS_ROW_STRIDE
                }
                c
            }
            runBench(target, "reaktor-struct", "random", n, rsBytes, warmupMs) {
                var c = 0L
                for (i in 0 until n) {
                    val off = RS_ROWS_OFF + perm[i] * RS_ROW_STRIDE
                    val id = bb.getLong(off + O_ID)
                    val nl = bb.getInt(off + O_NAME)
                    val el = bb.getInt(off + O_EMAIL)
                    val e0 = if (el <= 12) {
                        bb.get(off + O_EMAIL + 4).toInt() and 0xFF
                    } else {
                        bb.get(bb.getInt(off + O_EMAIL + 12) shl 3).toInt() and 0xFF
                    }
                    c += idMix(id) + nl + e0
                }
                c
            }
            runBench(target, "reaktor-struct", "name_eq", n, rsBytes, warmupMs) {
                var c = 0L
                var off = RS_ROWS_OFF
                for (i in 0 until n) {
                    if (bb.getLong(off + O_NAME) == k0 && bb.getLong(off + O_NAME + 8) == k1) c++
                    off += RS_ROW_STRIDE
                }
                c
            }
            runBench(target, "reaktor-struct", "verify", n, rsBytes, warmupMs) {
                verifyRsDirectBuffer(bb, rsBytes.toInt())
            }
            runBench(target, "reaktor-struct", "wire_scan", n, rsBytes, warmupMs) {
                if (verifyRsDirectBuffer(bb, rsBytes.toInt()) != 0L) return@runBench 0L
                var s = 0.0
                var off = RS_ROWS_OFF
                for (i in 0 until n) {
                    s += bb.getDouble(off + O_SCORE) + bb.getInt(off + O_AGE)
                    off += RS_ROW_STRIDE
                }
                scoreCheck(s)
            }
            runBench(target, "reaktor-struct", "build", n, rsBytes, warmupMs) { buildRsDirectBuffer(bb, src) }
            buildRsDirectBuffer(bb, src)
            runBench(target, "reaktor-struct", "update", n, rsBytes, warmupMs) {
                var off = RS_ROWS_OFF
                for (i in 0 until n) {
                    bb.putInt(off + O_AGE, bb.getInt(off + O_AGE) + 1)
                    bb.putDouble(off + O_SCORE, bb.getDouble(off + O_SCORE) + 0.5)
                    off += RS_ROW_STRIDE
                }
                n.toLong()
            }
        }

        runCommonFormats(target, n, src, perm, warmupMs)
    }
}
