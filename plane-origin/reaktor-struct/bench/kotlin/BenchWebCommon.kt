package bench.web

import bench.fb.Person as FbPerson
import bench.fb.PersonList as FbPersonList
import bench.fb.PersonOffsetArray
import com.google.flatbuffers.kotlin.ArrayReadWriteBuffer
import com.google.flatbuffers.kotlin.FlatBufferBuilder
import kotlin.math.roundToLong
import kotlin.time.TimeSource

class XorShift32(seed: Int) {
    private var s: Int = seed
    fun next(): Long {
        var x = s
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        s = x
        return x.toLong() and 0xFFFFFFFFL
    }
}

val FIRST_NAMES = arrayOf(
    "Asha", "Ravi", "Meera", "Kabir", "Ananya", "Vikram", "Ishaan", "Priya",
    "Arjun", "Devika", "Rohan", "Sanjana", "Nikhil", "Tara", "Yusuf", "Zoya"
)

class PersonObj(
    val id: Long,
    var score: Double,
    val balance: Double,
    var age: Int,
    val level: Int,
    val active: Boolean,
    val name: String,
    val email: String,
)

fun makePeople(n: Int): Array<PersonObj> {
    val rng = XorShift32(42)
    return Array(n) { i ->
        val r1 = rng.next()
        val r2 = rng.next()
        val r3 = rng.next()
        val r4 = rng.next()
        val id = 1000000000000L + i.toLong() * 7919L
        val score = (r1 % 100000L).toDouble() / 1000.0
        val balance = (r2 % 10000000L).toDouble() / 100.0
        val age = 18 + (r3 % 63L).toInt()
        val level = ((r3 ushr 8) % 10L).toInt()
        val active = ((r3 ushr 16) % 10L) < 7L
        val first = FIRST_NAMES[(r4 and 15L).toInt()]
        val name = if (((r4 ushr 4) and 3L) != 0L) {
            "$first ${('A'.code + ((r4 ushr 6) % 26L).toInt()).toChar()}"
        } else first
        val lower = first[0].lowercaseChar() + first.substring(1)
        val email = "$lower${(r4 ushr 12) % 100000L}@example.com"
        PersonObj(id, score, balance, age, level, active, name, email)
    }
}

fun makePerm(n: Int): IntArray {
    val perm = IntArray(n) { it }
    val rng = XorShift32(7)
    for (i in n downTo 2) {
        val j = (rng.next() % i.toLong()).toInt()
        val t = perm[i - 1]; perm[i - 1] = perm[j]; perm[j] = t
    }
    return perm
}

fun idMix(id: Long): Long = ((id and 0xFFFFFFFFL) xor (id ushr 32)) and 0xFFFFL
fun scoreCheck(s: Double): Long = (s * 1000.0).roundToLong()

fun fmt3(v: Double): String {
    val scaled = (v * 1000.0).roundToLong()
    val whole = scaled / 1000L
    val frac = (scaled % 1000L).let { if (it < 0) -it else it }
    val fStr = when {
        frac < 10 -> "00$frac"
        frac < 100 -> "0$frac"
        else -> "$frac"
    }
    return "$whole.$fStr"
}

var SINK_WEB: Long = 0L

fun runBench(
    target: String,
    fmt: String,
    op: String,
    n: Int,
    bytes: Long,
    warmupMs: Long = 80L,
    fn: () -> Long,
) {
    val check = fn()
    val m0 = TimeSource.Monotonic.markNow()
    var acc = 0L
    while (m0.elapsedNow().inWholeNanoseconds < warmupMs * 1_000_000L) acc += fn()
    var reps = 1L
    while (true) {
        val m = TimeSource.Monotonic.markNow()
        var r = 0L
        while (r < reps) { acc += fn(); r++ }
        if (m.elapsedNow().inWholeNanoseconds >= 20_000_000L || reps >= (1L shl 19)) break
        reps = reps shl 1
    }
    val samples = DoubleArray(11)
    for (k in 0 until 11) {
        val m = TimeSource.Monotonic.markNow()
        var r = 0L
        while (r < reps) { acc += fn(); r++ }
        samples[k] = m.elapsedNow().inWholeNanoseconds.toDouble() / (reps.toDouble() * n.toDouble())
    }
    samples.sort()
    SINK_WEB += acc
    println("RESULT,$target,kotlin,$fmt,$op,$n,${fmt3(samples[0])},${fmt3(samples[5])},$bytes,$check")
}

const val RS_ARRAY_HDR = 64
const val RS_ROWS_OFF = 72
const val RS_ROW_STRIDE = 72
const val O_ID = 0
const val O_SCORE = 8
const val O_BALANCE = 16
const val O_AGE = 24
const val O_LEVEL = 28
const val O_ACTIVE = 32
const val O_NAME = 40
const val O_EMAIL = 56

// Wire-exact Proto3 codec (matches protoc 36.2 person.proto byte-for-byte)
private fun varintSizeU64(v0: Long): Int {
    var v = v0; var n = 1
    while ((v ushr 7) != 0L) { v = v ushr 7; n++ }
    return n
}
private fun writeVarintU64(out: ByteArray, pos0: Int, v0: Long): Int {
    var pos = pos0; var v = v0
    while ((v ushr 7) != 0L) {
        out[pos++] = ((v and 0x7FL) or 0x80L).toByte()
        v = v ushr 7
    }
    out[pos++] = v.toByte()
    return pos
}
private fun writeFixed64(out: ByteArray, pos0: Int, bits: Long): Int {
    out[pos0] = bits.toByte(); out[pos0 + 1] = (bits ushr 8).toByte()
    out[pos0 + 2] = (bits ushr 16).toByte(); out[pos0 + 3] = (bits ushr 24).toByte()
    out[pos0 + 4] = (bits ushr 32).toByte(); out[pos0 + 5] = (bits ushr 40).toByte()
    out[pos0 + 6] = (bits ushr 48).toByte(); out[pos0 + 7] = (bits ushr 56).toByte()
    return pos0 + 8
}
private fun readFixed64(buf: ByteArray, pos: Int): Long =
    (buf[pos].toLong() and 0xFFL) or
        ((buf[pos + 1].toLong() and 0xFFL) shl 8) or
        ((buf[pos + 2].toLong() and 0xFFL) shl 16) or
        ((buf[pos + 3].toLong() and 0xFFL) shl 24) or
        ((buf[pos + 4].toLong() and 0xFFL) shl 32) or
        ((buf[pos + 5].toLong() and 0xFFL) shl 40) or
        ((buf[pos + 6].toLong() and 0xFFL) shl 48) or
        ((buf[pos + 7].toLong() and 0xFFL) shl 56)

fun pbEncode(src: Array<PersonObj>): ByteArray {
    val n = src.size
    val sizes = IntArray(n)
    var total = 0
    for (i in 0 until n) {
        val p = src[i]
        var sz = 0
        if (p.id != 0L) sz += 1 + varintSizeU64(p.id)
        if (p.score != 0.0) sz += 9
        if (p.balance != 0.0) sz += 9
        if (p.age != 0) sz += 1 + varintSizeU64(p.age.toLong() and 0xFFFFFFFFL)
        if (p.level != 0) sz += 1 + varintSizeU64(p.level.toLong() and 0xFFFFFFFFL)
        if (p.active) sz += 2
        if (p.name.isNotEmpty()) sz += 1 + varintSizeU64(p.name.length.toLong()) + p.name.length
        if (p.email.isNotEmpty()) sz += 1 + varintSizeU64(p.email.length.toLong()) + p.email.length
        sizes[i] = sz
        total += 1 + varintSizeU64(sz.toLong()) + sz
    }
    val out = ByteArray(total)
    var pos = 0
    for (i in 0 until n) {
        val p = src[i]
        out[pos++] = 0x0A
        pos = writeVarintU64(out, pos, sizes[i].toLong())
        if (p.id != 0L) { out[pos++] = 0x08; pos = writeVarintU64(out, pos, p.id) }
        if (p.score != 0.0) { out[pos++] = 0x11; pos = writeFixed64(out, pos, p.score.toRawBits()) }
        if (p.balance != 0.0) { out[pos++] = 0x19; pos = writeFixed64(out, pos, p.balance.toRawBits()) }
        if (p.age != 0) { out[pos++] = 0x20; pos = writeVarintU64(out, pos, p.age.toLong() and 0xFFFFFFFFL) }
        if (p.level != 0) { out[pos++] = 0x28; pos = writeVarintU64(out, pos, p.level.toLong() and 0xFFFFFFFFL) }
        if (p.active) { out[pos++] = 0x30; out[pos++] = 1 }
        val nm = p.name
        if (nm.isNotEmpty()) {
            out[pos++] = 0x3A; pos = writeVarintU64(out, pos, nm.length.toLong())
            for (k in 0 until nm.length) out[pos++] = nm[k].code.toByte()
        }
        val em = p.email
        if (em.isNotEmpty()) {
            out[pos++] = 0x42; pos = writeVarintU64(out, pos, em.length.toLong())
            for (k in 0 until em.length) out[pos++] = em[k].code.toByte()
        }
    }
    return out
}

fun pbDecode(buf: ByteArray, expectedN: Int): ArrayList<PersonObj> {
    val len = buf.size
    var pos = 0
    val res = ArrayList<PersonObj>(expectedN)
    while (pos < len) {
        val tag = buf[pos++].toInt() and 0xFF
        if (tag != 0x0A) break
        var msgLen = 0; var sh = 0
        while (true) {
            val b = buf[pos++].toInt() and 0xFF
            msgLen = msgLen or ((b and 0x7F) shl sh)
            if ((b and 0x80) == 0) break
            sh += 7
        }
        val end = pos + msgLen
        var id = 0L; var score = 0.0; var balance = 0.0; var age = 0; var level = 0
        var active = false; var name = ""; var email = ""
        while (pos < end) {
            when (buf[pos++].toInt() and 0xFF) {
                0x08 -> {
                    var v = 0L; var s = 0
                    while (true) { val b = buf[pos++].toInt() and 0xFF; v = v or ((b and 0x7F).toLong() shl s); if ((b and 0x80) == 0) break; s += 7 }
                    id = v
                }
                0x11 -> { score = Double.fromBits(readFixed64(buf, pos)); pos += 8 }
                0x19 -> { balance = Double.fromBits(readFixed64(buf, pos)); pos += 8 }
                0x20 -> {
                    var v = 0; var s = 0
                    while (true) { val b = buf[pos++].toInt() and 0xFF; v = v or ((b and 0x7F) shl s); if ((b and 0x80) == 0) break; s += 7 }
                    age = v
                }
                0x28 -> {
                    var v = 0; var s = 0
                    while (true) { val b = buf[pos++].toInt() and 0xFF; v = v or ((b and 0x7F) shl s); if ((b and 0x80) == 0) break; s += 7 }
                    level = v
                }
                0x30 -> { active = buf[pos++] != 0.toByte() }
                0x3A -> {
                    var sl = 0; var s = 0
                    while (true) { val b = buf[pos++].toInt() and 0xFF; sl = sl or ((b and 0x7F) shl s); if ((b and 0x80) == 0) break; s += 7 }
                    name = buf.decodeToString(pos, pos + sl); pos += sl
                }
                0x42 -> {
                    var sl = 0; var s = 0
                    while (true) { val b = buf[pos++].toInt() and 0xFF; sl = sl or ((b and 0x7F) shl s); if ((b and 0x80) == 0) break; s += 7 }
                    email = buf.decodeToString(pos, pos + sl); pos += sl
                }
            }
        }
        res.add(PersonObj(id, score, balance, age, level, active, name, email))
    }
    return res
}

fun jsonEncode(src: Array<PersonObj>): String {
    val sb = StringBuilder(src.size * 145)
    sb.append('[')
    for (i in 0 until src.size) {
        if (i > 0) sb.append(',')
        val p = src[i]
        sb.append("{\"id\":").append(p.id)
            .append(",\"score\":").append(p.score)
            .append(",\"balance\":").append(p.balance)
            .append(",\"age\":").append(p.age)
            .append(",\"level\":").append(p.level)
            .append(",\"active\":").append(p.active)
            .append(",\"name\":\"").append(p.name)
            .append("\",\"email\":\"").append(p.email)
            .append("\"}")
    }
    sb.append(']')
    return sb.toString()
}

fun jsonDecode(s: String, expectedN: Int): ArrayList<PersonObj> {
    val len = s.length
    var pos = 0
    val out = ArrayList<PersonObj>(expectedN)
    fun skipWs() { while (pos < len && s[pos] <= ' ') pos++ }
    fun readStr(): String {
        pos++
        val start = pos
        while (pos < len && s[pos] != '"') pos++
        val r = s.substring(start, pos)
        pos++
        return r
    }
    fun readNumToken(): String {
        val start = pos
        while (pos < len) {
            val c = s[pos]
            if (c == ',' || c == '}' || c == ']' || c <= ' ') break
            pos++
        }
        return s.substring(start, pos)
    }
    skipWs()
    if (pos < len && s[pos] == '[') pos++
    while (pos < len) {
        skipWs()
        if (pos >= len || s[pos] == ']') break
        if (s[pos] == ',') { pos++; continue }
        if (s[pos] != '{') break
        pos++
        var id = 0L; var score = 0.0; var balance = 0.0; var age = 0; var level = 0
        var active = false; var name = ""; var email = ""
        while (pos < len) {
            skipWs()
            if (s[pos] == '}') { pos++; break }
            if (s[pos] == ',') { pos++; continue }
            val k = readStr()
            skipWs()
            if (s[pos] == ':') pos++
            skipWs()
            when (k) {
                "id" -> id = readNumToken().toLong()
                "score" -> score = readNumToken().toDouble()
                "balance" -> balance = readNumToken().toDouble()
                "age" -> age = readNumToken().toInt()
                "level" -> level = readNumToken().toInt()
                "active" -> { if (s[pos] == 't') { active = true; pos += 4 } else { active = false; pos += 5 } }
                "name" -> name = readStr()
                "email" -> email = readStr()
            }
        }
        out.add(PersonObj(id, score, balance, age, level, active, name, email))
    }
    return out
}

fun runWebCommonFormats(target: String, n: Int, src: Array<PersonObj>, perm: IntArray) {
    val keyStr = "Asha K"

    // 1. RAW KOTLIN
    run {
        val nat = Array(n) { i ->
            val p = src[i]
            PersonObj(p.id, p.score, p.balance, p.age, p.level, p.active, p.name, p.email)
        }
        val estBytes = n.toLong() * 96L
        runBench(target, "raw-kotlin", "scan", n, estBytes) {
            var s = 0.0
            for (i in 0 until n) { val p = nat[i]; s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "raw-kotlin", "filter", n, estBytes) {
            var c = 0L
            for (i in 0 until n) { val p = nat[i]; if (p.active && p.level > 5) c++ }
            c
        }
        runBench(target, "raw-kotlin", "random", n, estBytes) {
            var c = 0L
            for (i in 0 until n) { val p = nat[perm[i]]; c += idMix(p.id) + p.name.length + p.email[0].code }
            c
        }
        runBench(target, "raw-kotlin", "name_eq", n, estBytes) {
            var c = 0L
            for (i in 0 until n) if (nat[i].name == keyStr) c++
            c
        }
        runBench(target, "raw-kotlin", "update", n, estBytes) {
            for (i in 0 until n) { val p = nat[i]; p.age += 1; p.score += 0.5 }
            n.toLong()
        }
        runBench(target, "raw-kotlin", "build", n, estBytes) {
            val out = Array(n) { i ->
                val p = src[i]
                PersonObj(p.id, p.score, p.balance, p.age, p.level, p.active, p.name, p.email)
            }
            out.size.toLong()
        }
    }

    // 3. FLATBUFFERS (official flatc --kotlin-kmp + flatbuffers-kotlin)
    run {
        fun buildFb(): ByteArray {
            val fbb = FlatBufferBuilder(n * 128 + 1024)
            val offs = PersonOffsetArray(n) { i ->
                val p = src[i]
                val nm = fbb.createString(p.name)
                val em = fbb.createString(p.email)
                FbPerson.createPerson(fbb, p.id, p.score, p.balance, p.age, p.level, p.active, nm, em)
            }
            val vec = FbPersonList.createPeopleVector(fbb, offs)
            val root = FbPersonList.createPersonList(fbb, vec)
            fbb.finish(root)
            return fbb.sizedByteArray()
        }
        val fbWire = buildFb()
        val fbBytes = fbWire.size.toLong()
        val list = FbPersonList.asRoot(ArrayReadWriteBuffer(fbWire))
        val tmp = FbPerson()

        runBench(target, "flatbuffers", "scan", n, fbBytes) {
            var s = 0.0
            for (i in 0 until n) { val p = list.people(tmp, i)!!; s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "flatbuffers", "filter", n, fbBytes) {
            var c = 0L
            for (i in 0 until n) { val p = list.people(tmp, i)!!; if (p.active && p.level > 5) c++ }
            c
        }
        runBench(target, "flatbuffers", "random", n, fbBytes) {
            var c = 0L
            for (i in 0 until n) {
                val p = list.people(tmp, perm[i])!!
                val nm = p.name!!; val em = p.email!!
                c += idMix(p.id) + nm.length + em[0].code
            }
            c
        }
        runBench(target, "flatbuffers", "name_eq", n, fbBytes) {
            var c = 0L
            for (i in 0 until n) { val p = list.people(tmp, i)!!; if (p.name == keyStr) c++ }
            c
        }
        runBench(target, "flatbuffers", "wire_scan", n, fbBytes) {
            val l2 = FbPersonList.asRoot(ArrayReadWriteBuffer(fbWire))
            var s = 0.0
            for (i in 0 until n) { val p = l2.people(tmp, i)!!; s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "flatbuffers", "build", n, fbBytes) { buildFb().size.toLong() }
    }

    // 4. JSON
    run {
        val jsonStr = jsonEncode(src)
        val jsonBytes = jsonStr.length.toLong()
        val parsed = jsonDecode(jsonStr, n)

        runBench(target, "json", "scan", n, jsonBytes) {
            var s = 0.0
            for (i in 0 until n) { val p = parsed[i]; s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "json", "filter", n, jsonBytes) {
            var c = 0L
            for (i in 0 until n) { val p = parsed[i]; if (p.active && p.level > 5) c++ }
            c
        }
        runBench(target, "json", "random", n, jsonBytes) {
            var c = 0L
            for (i in 0 until n) { val p = parsed[perm[i]]; c += idMix(p.id) + p.name.length + p.email[0].code }
            c
        }
        runBench(target, "json", "name_eq", n, jsonBytes) {
            var c = 0L
            for (i in 0 until n) if (parsed[i].name == keyStr) c++
            c
        }
        runBench(target, "json", "decode", n, jsonBytes) { jsonDecode(jsonStr, n).size.toLong() }
        runBench(target, "json", "wire_scan", n, jsonBytes) {
            val arr = jsonDecode(jsonStr, n)
            var s = 0.0
            for (i in 0 until arr.size) { val p = arr[i]; s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "json", "build", n, jsonBytes) { jsonEncode(src).length.toLong() }
        runBench(target, "json", "update", n, jsonBytes) {
            for (i in 0 until n) { val p = parsed[i]; p.age += 1; p.score += 0.5 }
            n.toLong()
        }
    }

    // 5. PROTOBUF
    run {
        val pbWire = pbEncode(src)
        val pbBytes = pbWire.size.toLong()
        val parsed = pbDecode(pbWire, n)

        runBench(target, "protobuf", "scan", n, pbBytes) {
            var s = 0.0
            for (i in 0 until n) { val p = parsed[i]; s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "protobuf", "filter", n, pbBytes) {
            var c = 0L
            for (i in 0 until n) { val p = parsed[i]; if (p.active && p.level > 5) c++ }
            c
        }
        runBench(target, "protobuf", "random", n, pbBytes) {
            var c = 0L
            for (i in 0 until n) { val p = parsed[perm[i]]; c += idMix(p.id) + p.name.length + p.email[0].code }
            c
        }
        runBench(target, "protobuf", "name_eq", n, pbBytes) {
            var c = 0L
            for (i in 0 until n) if (parsed[i].name == keyStr) c++
            c
        }
        runBench(target, "protobuf", "decode", n, pbBytes) { pbDecode(pbWire, n).size.toLong() }
        runBench(target, "protobuf", "wire_scan", n, pbBytes) {
            val arr = pbDecode(pbWire, n)
            var s = 0.0
            for (i in 0 until arr.size) { val p = arr[i]; s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "protobuf", "build", n, pbBytes) { pbEncode(src).size.toLong() }
        runBench(target, "protobuf", "update", n, pbBytes) {
            for (i in 0 until n) { val p = parsed[i]; p.age += 1; p.score += 0.5 }
            n.toLong()
        }
    }
}
