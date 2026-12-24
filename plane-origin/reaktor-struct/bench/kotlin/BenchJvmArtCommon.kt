package bench

import bench.fb.Person as FbPerson
import bench.fb.PersonList as FbPersonList
import bench.pb.PersonProto
import com.google.flatbuffers.FlatBufferBuilder
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeStructure
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong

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

object PersonSerializer : KSerializer<PersonObj> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("Person") {
        element<Long>("id")
        element<Double>("score")
        element<Double>("balance")
        element<Int>("age")
        element<Int>("level")
        element<Boolean>("active")
        element<String>("name")
        element<String>("email")
    }

    override fun serialize(encoder: Encoder, value: PersonObj) {
        encoder.encodeStructure(descriptor) {
            encodeLongElement(descriptor, 0, value.id)
            encodeDoubleElement(descriptor, 1, value.score)
            encodeDoubleElement(descriptor, 2, value.balance)
            encodeIntElement(descriptor, 3, value.age)
            encodeIntElement(descriptor, 4, value.level)
            encodeBooleanElement(descriptor, 5, value.active)
            encodeStringElement(descriptor, 6, value.name)
            encodeStringElement(descriptor, 7, value.email)
        }
    }

    override fun deserialize(decoder: Decoder): PersonObj = decoder.decodeStructure(descriptor) {
        var id = 0L; var score = 0.0; var balance = 0.0; var age = 0; var level = 0
        var active = false; var name = ""; var email = ""
        while (true) {
            when (val i = decodeElementIndex(descriptor)) {
                0 -> id = decodeLongElement(descriptor, 0)
                1 -> score = decodeDoubleElement(descriptor, 1)
                2 -> balance = decodeDoubleElement(descriptor, 2)
                3 -> age = decodeIntElement(descriptor, 3)
                4 -> level = decodeIntElement(descriptor, 4)
                5 -> active = decodeBooleanElement(descriptor, 5)
                6 -> name = decodeStringElement(descriptor, 6)
                7 -> email = decodeStringElement(descriptor, 7)
                CompositeDecoder.DECODE_DONE -> break
                else -> error("Unexpected index $i")
            }
        }
        PersonObj(id, score, balance, age, level, active, name, email)
    }
}

val PERSON_LIST_SERIALIZER = ListSerializer(PersonSerializer)
val JSON_CODEC = Json { ignoreUnknownKeys = true }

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

@Volatile
var SINK: Long = 0L

fun runBench(
    target: String,
    fmt: String,
    op: String,
    n: Int,
    bytes: Long,
    warmupMs: Long = 400L,
    fn: () -> Long,
) {
    val check = fn()
    var acc = 0L
    val wEnd = System.nanoTime() + warmupMs * 1_000_000L
    while (System.nanoTime() < wEnd) acc += fn()
    var reps = 1L
    while (true) {
        val t0 = System.nanoTime()
        var r = 0L
        while (r < reps) { acc += fn(); r++ }
        if (System.nanoTime() - t0 >= 20_000_000L || reps >= (1L shl 20)) break
        reps = reps shl 1
    }
    val samples = DoubleArray(11)
    for (k in 0 until 11) {
        val t0 = System.nanoTime()
        var r = 0L
        while (r < reps) { acc += fn(); r++ }
        samples[k] = (System.nanoTime() - t0).toDouble() / (reps.toDouble() * n.toDouble())
    }
    samples.sort()
    SINK += acc
    println(
        "RESULT,$target,kotlin,$fmt,$op,$n,${"%.3f".format(samples[0])},${"%.3f".format(samples[5])},$bytes,$check"
    )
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

fun runCommonFormats(target: String, n: Int, src: Array<PersonObj>, perm: IntArray, warmupMs: Long) {
    val keyStr = "Asha K"

    // 1. RAW KOTLIN (Array<PersonObj>)
    run {
        val nat = Array(n) { i ->
            val p = src[i]
            PersonObj(p.id, p.score, p.balance, p.age, p.level, p.active, p.name, p.email)
        }
        val estBytes = n.toLong() * 96L
        runBench(target, "raw-kotlin", "scan", n, estBytes, warmupMs) {
            var s = 0.0
            for (i in 0 until n) { val p = nat[i]; s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "raw-kotlin", "filter", n, estBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) { val p = nat[i]; if (p.active && p.level > 5) c++ }
            c
        }
        runBench(target, "raw-kotlin", "random", n, estBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) {
                val p = nat[perm[i]]
                c += idMix(p.id) + p.name.length + p.email[0].code
            }
            c
        }
        runBench(target, "raw-kotlin", "name_eq", n, estBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) if (nat[i].name == keyStr) c++
            c
        }
        runBench(target, "raw-kotlin", "update", n, estBytes, warmupMs) {
            for (i in 0 until n) { val p = nat[i]; p.age += 1; p.score += 0.5 }
            n.toLong()
        }
        runBench(target, "raw-kotlin", "build", n, estBytes, warmupMs) {
            val out = Array(n) { i ->
                val p = src[i]
                PersonObj(p.id, p.score, p.balance, p.age, p.level, p.active, p.name, p.email)
            }
            out.size.toLong()
        }
    }

    // 3. FLATBUFFERS (official flatc --kotlin --gen-mutable)
    run {
        val fbb = FlatBufferBuilder(n * 128 + 1024)
        val offs = IntArray(n)
        fun buildFb(): ByteArray {
            fbb.clear()
            for (i in 0 until n) {
                val p = src[i]
                val nm = fbb.createString(p.name)
                val em = fbb.createString(p.email)
                offs[i] = FbPerson.createPerson(fbb, p.id, p.score, p.balance, p.age, p.level, p.active, nm, em)
            }
            val vec = FbPersonList.createPeopleVector(fbb, offs)
            val root = FbPersonList.createPersonList(fbb, vec)
            fbb.finish(root)
            return fbb.sizedByteArray()
        }
        val fbWire = buildFb()
        val fbBytes = fbWire.size.toLong()
        val bb = ByteBuffer.wrap(fbWire).order(ByteOrder.LITTLE_ENDIAN)
        val list = FbPersonList.getRootAsPersonList(bb)
        val tmp = FbPerson()

        runBench(target, "flatbuffers", "scan", n, fbBytes, warmupMs) {
            var s = 0.0
            for (i in 0 until n) {
                val p = list.people(tmp, i)!!
                s += p.score + p.age
            }
            scoreCheck(s)
        }
        runBench(target, "flatbuffers", "filter", n, fbBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) {
                val p = list.people(tmp, i)!!
                if (p.active && p.level > 5) c++
            }
            c
        }
        runBench(target, "flatbuffers", "random", n, fbBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) {
                val p = list.people(tmp, perm[i])!!
                val nbb = p.nameAsByteBuffer!!
                val ebb = p.emailAsByteBuffer!!
                c += idMix(p.id) + nbb.remaining() + (ebb.get(ebb.position()).toInt() and 0xFF)
            }
            c
        }
        runBench(target, "flatbuffers", "name_eq", n, fbBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) {
                val p = list.people(tmp, i)!!
                if (p.name == keyStr) c++
            }
            c
        }
        runBench(target, "flatbuffers", "wire_scan", n, fbBytes, warmupMs) {
            val l2 = FbPersonList.getRootAsPersonList(ByteBuffer.wrap(fbWire).order(ByteOrder.LITTLE_ENDIAN))
            var s = 0.0
            for (i in 0 until n) {
                val p = l2.people(tmp, i)!!
                s += p.score + p.age
            }
            scoreCheck(s)
        }
        runBench(target, "flatbuffers", "build", n, fbBytes, warmupMs) { buildFb().size.toLong() }
        val fbMut = fbWire.copyOf()
        val mlist = FbPersonList.getRootAsPersonList(ByteBuffer.wrap(fbMut).order(ByteOrder.LITTLE_ENDIAN))
        runBench(target, "flatbuffers", "update", n, fbBytes, warmupMs) {
            for (i in 0 until n) {
                val p = mlist.people(tmp, i)!!
                p.mutateAge(p.age + 1)
                p.mutateScore(p.score + 0.5)
            }
            n.toLong()
        }
    }

    // 4. JSON (official kotlinx.serialization.json 1.9.0)
    run {
        val srcList = src.toList()
        val jsonStr = JSON_CODEC.encodeToString(PERSON_LIST_SERIALIZER, srcList)
        val jsonBytes = jsonStr.length.toLong()
        val parsed = JSON_CODEC.decodeFromString(PERSON_LIST_SERIALIZER, jsonStr)

        runBench(target, "json", "scan", n, jsonBytes, warmupMs) {
            var s = 0.0
            for (i in 0 until n) { val p = parsed[i]; s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "json", "filter", n, jsonBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) { val p = parsed[i]; if (p.active && p.level > 5) c++ }
            c
        }
        runBench(target, "json", "random", n, jsonBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) {
                val p = parsed[perm[i]]
                c += idMix(p.id) + p.name.length + p.email[0].code
            }
            c
        }
        runBench(target, "json", "name_eq", n, jsonBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) if (parsed[i].name == keyStr) c++
            c
        }
        runBench(target, "json", "decode", n, jsonBytes, warmupMs) {
            JSON_CODEC.decodeFromString(PERSON_LIST_SERIALIZER, jsonStr).size.toLong()
        }
        runBench(target, "json", "wire_scan", n, jsonBytes, warmupMs) {
            val arr = JSON_CODEC.decodeFromString(PERSON_LIST_SERIALIZER, jsonStr)
            var s = 0.0
            for (i in 0 until arr.size) { val p = arr[i]; s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "json", "build", n, jsonBytes, warmupMs) {
            JSON_CODEC.encodeToString(PERSON_LIST_SERIALIZER, srcList).length.toLong()
        }
        runBench(target, "json", "update", n, jsonBytes, warmupMs) {
            for (i in 0 until n) { val p = parsed[i]; p.age += 1; p.score += 0.5 }
            n.toLong()
        }
    }

    // 5. PROTOBUF (official protoc 36.2 --java_out + protobuf-java 4.36.1)
    run {
        fun buildPb(): ByteArray {
            val lb = PersonProto.PersonList.newBuilder()
            for (i in 0 until n) {
                val p = src[i]
                lb.addPeople(
                    PersonProto.Person.newBuilder()
                        .setId(p.id)
                        .setScore(p.score)
                        .setBalance(p.balance)
                        .setAge(p.age)
                        .setLevel(p.level)
                        .setActive(p.active)
                        .setName(p.name)
                        .setEmail(p.email)
                        .build()
                )
            }
            return lb.build().toByteArray()
        }
        val pbWire = buildPb()
        val pbBytes = pbWire.size.toLong()
        val parsed = PersonProto.PersonList.parseFrom(pbWire)

        runBench(target, "protobuf", "scan", n, pbBytes, warmupMs) {
            var s = 0.0
            for (i in 0 until n) { val p = parsed.getPeople(i); s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "protobuf", "filter", n, pbBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) { val p = parsed.getPeople(i); if (p.active && p.level > 5) c++ }
            c
        }
        runBench(target, "protobuf", "random", n, pbBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) {
                val p = parsed.getPeople(perm[i])
                c += idMix(p.id) + p.name.length + p.email[0].code
            }
            c
        }
        runBench(target, "protobuf", "name_eq", n, pbBytes, warmupMs) {
            var c = 0L
            for (i in 0 until n) if (parsed.getPeople(i).name == keyStr) c++
            c
        }
        runBench(target, "protobuf", "decode", n, pbBytes, warmupMs) {
            PersonProto.PersonList.parseFrom(pbWire).peopleCount.toLong()
        }
        runBench(target, "protobuf", "wire_scan", n, pbBytes, warmupMs) {
            val l2 = PersonProto.PersonList.parseFrom(pbWire)
            var s = 0.0
            for (i in 0 until l2.peopleCount) { val p = l2.getPeople(i); s += p.score + p.age }
            scoreCheck(s)
        }
        runBench(target, "protobuf", "build", n, pbBytes, warmupMs) { buildPb().size.toLong() }
        runBench(target, "protobuf", "update", n, pbBytes, warmupMs) {
            val lb = parsed.toBuilder()
            for (i in 0 until n) {
                val pb = lb.getPeopleBuilder(i)
                pb.age = pb.age + 1
                pb.score = pb.score + 0.5
            }
            lb.peopleCount.toLong()
        }
    }
}
