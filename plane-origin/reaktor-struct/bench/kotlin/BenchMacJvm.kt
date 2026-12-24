package bench

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

private val LE_BYTE = ValueLayout.JAVA_BYTE
private val LE_INT = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)
private val LE_LONG = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)
private val LE_DOUBLE = ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN)

private fun buildRsSegment(seg: MemorySegment, src: Array<PersonObj>): Long {
    val n = src.size
    seg.asSlice(0L, RS_ROWS_OFF.toLong()).fill(0.toByte())
    val magic = "RKSTRUCT".toByteArray(StandardCharsets.US_ASCII)
    MemorySegment.copy(magic, 0, seg, LE_BYTE, 0L, 8)
    seg.set(LE_INT, 24L, 5)
    seg.set(LE_INT, 28L, 1)
    seg.set(LE_INT, 32L, RS_ROWS_OFF ushr 3)
    seg.set(LE_INT, 40L, 1)
    seg.set(LE_INT, RS_ARRAY_HDR.toLong(), n)
    seg.set(LE_INT, RS_ARRAY_HDR.toLong() + 4L, n)

    var cur = ((RS_ROWS_OFF.toLong() + n.toLong() * RS_ROW_STRIDE.toLong()) + 7L) and -8L
    var off = RS_ROWS_OFF.toLong()
    for (i in 0 until n) {
        val p = src[i]
        seg.set(LE_LONG, off + O_ID, p.id)
        seg.set(LE_DOUBLE, off + O_SCORE, p.score)
        seg.set(LE_DOUBLE, off + O_BALANCE, p.balance)
        seg.set(LE_INT, off + O_AGE, p.age)
        seg.set(LE_INT, off + O_LEVEL, p.level)
        seg.set(LE_LONG, off + O_ACTIVE, if (p.active) 1L else 0L)

        // name
        val nb = p.name.toByteArray(StandardCharsets.UTF_8)
        val nl = nb.size
        if (nl <= 12) {
            seg.set(LE_LONG, off + O_NAME, 0L)
            seg.set(LE_LONG, off + O_NAME + 8L, 0L)
            seg.set(LE_INT, off + O_NAME, nl)
            MemorySegment.copy(nb, 0, seg, LE_BYTE, off + O_NAME + 4L, nl)
        } else {
            val al = (nl + 7) and -8
            seg.set(LE_INT, off + O_NAME, nl)
            MemorySegment.copy(nb, 0, seg, LE_BYTE, off + O_NAME + 4L, 8)
            seg.set(LE_INT, off + O_NAME + 12L, (cur ushr 3).toInt())
            MemorySegment.copy(nb, 0, seg, LE_BYTE, cur, nl)
            for (k in nl until al) seg.set(LE_BYTE, cur + k, 0)
            cur += al
        }

        // email
        val eb = p.email.toByteArray(StandardCharsets.UTF_8)
        val el = eb.size
        if (el <= 12) {
            seg.set(LE_LONG, off + O_EMAIL, 0L)
            seg.set(LE_LONG, off + O_EMAIL + 8L, 0L)
            seg.set(LE_INT, off + O_EMAIL, el)
            MemorySegment.copy(eb, 0, seg, LE_BYTE, off + O_EMAIL + 4L, el)
        } else {
            val al = (el + 7) and -8
            seg.set(LE_INT, off + O_EMAIL, el)
            MemorySegment.copy(eb, 0, seg, LE_BYTE, off + O_EMAIL + 4L, 8)
            seg.set(LE_INT, off + O_EMAIL + 12L, (cur ushr 3).toInt())
            MemorySegment.copy(eb, 0, seg, LE_BYTE, cur, el)
            for (k in el until al) seg.set(LE_BYTE, cur + k, 0)
            cur += al
        }
        off += RS_ROW_STRIDE
    }
    seg.set(LE_LONG, 16L, cur)
    return cur
}

private fun verifyRsSegment(seg: MemorySegment, totalBytes: Long): Long {
    if (totalBytes < RS_ROWS_OFF) return 1L
    if (seg.get(LE_BYTE, 0L) != 'R'.code.toByte() || seg.get(LE_BYTE, 1L) != 'K'.code.toByte()) return 1L
    val n = seg.get(LE_INT, RS_ARRAY_HDR.toLong())
    val rowsEnd = RS_ROWS_OFF.toLong() + n.toLong() * RS_ROW_STRIDE.toLong()
    if (rowsEnd > totalBytes) return 1L
    val heapLo = (rowsEnd + 7L) and -8L
    var bad = 0L
    var off = RS_ROWS_OFF.toLong()
    for (i in 0 until n) {
        val actWord = seg.get(LE_LONG, off + O_ACTIVE)
        if ((actWord ushr 1) != 0L) bad = 1L
        val nl = seg.get(LE_INT, off + O_NAME)
        if (nl > 12) {
            val at = (seg.get(LE_INT, off + O_NAME + 12L).toLong() and 0xFFFFFFFFL) shl 3
            if (at < heapLo || at + nl > totalBytes || seg.get(LE_LONG, off + O_NAME + 4L) != seg.get(LE_LONG, at)) bad = 1L
        }
        val el = seg.get(LE_INT, off + O_EMAIL)
        if (el > 12) {
            val at = (seg.get(LE_INT, off + O_EMAIL + 12L).toLong() and 0xFFFFFFFFL) shl 3
            if (at < heapLo || at + el > totalBytes || seg.get(LE_LONG, off + O_EMAIL + 4L) != seg.get(LE_LONG, at)) bad = 1L
        }
        off += RS_ROW_STRIDE
    }
    return bad
}

fun main(args: Array<String>) {
    val target = if (args.isNotEmpty()) args[0] else "mac-jvm"
    val sizes = if (args.size > 1) args.drop(1).map { it.toInt() } else listOf(256, 20000, 200000)
    val warmupMs = 500L

    // Precompute key16 for "Asha K"
    val kb = ByteArray(16)
    kb[0] = 6
    "Asha K".toByteArray(StandardCharsets.US_ASCII).copyInto(kb, 4)
    val ks = MemorySegment.ofArray(kb)
    val k0 = ks.get(LE_LONG, 0L)
    val k1 = ks.get(LE_LONG, 8L)

    for (n in sizes) {
        val src = makePeople(n)
        val perm = makePerm(n)

        // 2. REAKTOR-STRUCT (JVM 22+ FFM MemorySegment, Arena.ofShared())
        Arena.ofShared().use { arena ->
            val seg = arena.allocate(RS_ROWS_OFF.toLong() + n.toLong() * 144L + 4096L, 64L)
            val rsBytes = buildRsSegment(seg, src)

            runBench(target, "reaktor-struct", "scan", n, rsBytes, warmupMs) {
                var s = 0.0
                var off = RS_ROWS_OFF.toLong()
                for (i in 0 until n) {
                    s += seg.get(LE_DOUBLE, off + O_SCORE) + seg.get(LE_INT, off + O_AGE)
                    off += RS_ROW_STRIDE
                }
                scoreCheck(s)
            }
            runBench(target, "reaktor-struct", "filter", n, rsBytes, warmupMs) {
                var c = 0L
                var off = RS_ROWS_OFF.toLong()
                for (i in 0 until n) {
                    if (seg.get(LE_BYTE, off + O_ACTIVE) != 0.toByte() && seg.get(LE_INT, off + O_LEVEL) > 5) c++
                    off += RS_ROW_STRIDE
                }
                c
            }
            runBench(target, "reaktor-struct", "random", n, rsBytes, warmupMs) {
                var c = 0L
                for (i in 0 until n) {
                    val off = RS_ROWS_OFF.toLong() + perm[i].toLong() * RS_ROW_STRIDE.toLong()
                    val id = seg.get(LE_LONG, off + O_ID)
                    val nl = seg.get(LE_INT, off + O_NAME)
                    val el = seg.get(LE_INT, off + O_EMAIL)
                    val e0 = if (el <= 12) {
                        seg.get(LE_BYTE, off + O_EMAIL + 4L).toInt() and 0xFF
                    } else {
                        val at = (seg.get(LE_INT, off + O_EMAIL + 12L).toLong() and 0xFFFFFFFFL) shl 3
                        seg.get(LE_BYTE, at).toInt() and 0xFF
                    }
                    c += idMix(id) + nl + e0
                }
                c
            }
            runBench(target, "reaktor-struct", "name_eq", n, rsBytes, warmupMs) {
                var c = 0L
                var off = RS_ROWS_OFF.toLong()
                for (i in 0 until n) {
                    if (seg.get(LE_LONG, off + O_NAME) == k0 && seg.get(LE_LONG, off + O_NAME + 8L) == k1) c++
                    off += RS_ROW_STRIDE
                }
                c
            }
            runBench(target, "reaktor-struct", "verify", n, rsBytes, warmupMs) {
                verifyRsSegment(seg, rsBytes)
            }
            runBench(target, "reaktor-struct", "wire_scan", n, rsBytes, warmupMs) {
                if (verifyRsSegment(seg, rsBytes) != 0L) return@runBench 0L
                var s = 0.0
                var off = RS_ROWS_OFF.toLong()
                for (i in 0 until n) {
                    s += seg.get(LE_DOUBLE, off + O_SCORE) + seg.get(LE_INT, off + O_AGE)
                    off += RS_ROW_STRIDE
                }
                scoreCheck(s)
            }
            runBench(target, "reaktor-struct", "build", n, rsBytes, warmupMs) { buildRsSegment(seg, src) }
            buildRsSegment(seg, src)
            runBench(target, "reaktor-struct", "update", n, rsBytes, warmupMs) {
                var off = RS_ROWS_OFF.toLong()
                for (i in 0 until n) {
                    seg.set(LE_INT, off + O_AGE, seg.get(LE_INT, off + O_AGE) + 1)
                    seg.set(LE_DOUBLE, off + O_SCORE, seg.get(LE_DOUBLE, off + O_SCORE) + 0.5)
                    off += RS_ROW_STRIDE
                }
                n.toLong()
            }
        }

        runCommonFormats(target, n, src, perm, warmupMs)
    }
}
