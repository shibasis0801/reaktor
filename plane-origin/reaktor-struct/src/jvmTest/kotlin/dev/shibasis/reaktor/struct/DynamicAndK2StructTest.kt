package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

enum class ScoreTier {
    @Tag(0)
    BRONZE,

    @Tag(1)
    SILVER,

    @Tag(2)
    GOLD,
}

// Plain data class NOT implementing Struct directly — pulled in automatically via transitive closure!
data class ScoreTag(
    val key: String,
    val priority: Int,
)

data class ScoreReq(
    val userId: Long,
    val weight: Double,
    val label: String,
    val count: Int,
    val tags: List<String>,
    val primaryTag: ScoreTag?,
    val scoresByRegion: Map<String, Double>,
    val tier: ScoreTier,
) : Struct

data class ScoreResp(
    val score: Double,
    val tag: String,
    val accepted: Boolean,
) : Struct

class DynamicAndK2StructTest {

    @Test
    fun k2CompilerPluginSynthesizesTransitiveClosureCodecWithoutKspOrAnnotations() {
        val req = ScoreReq(
            userId = 42L,
            weight = 1.5,
            label = "checkout-flow-long-string",
            count = 10,
            tags = listOf("fast", "verified", "multi-word-tag-string"),
            primaryTag = ScoreTag(key = "region", priority = 7),
            scoresByRegion = mapOf("us" to 99.5, "in" to 100.0),
            tier = ScoreTier.GOLD,
        )

        val bytes = Struct.encode(req)
        assertTrue(BlockVerifier.verify(bytes).ok, "K2-encoded block must pass strict Rev 4 BlockVerifier")

        val decoded = Struct.decode<ScoreReq>(bytes)
        assertEquals(req, decoded)

        // Optional nested transitive struct absent (null)
        val reqNoTag = req.copy(primaryTag = null, tags = emptyList(), scoresByRegion = emptyMap())
        val bytesNoTag = Struct.encode(reqNoTag)
        assertTrue(BlockVerifier.verify(bytesNoTag).ok)
        val decodedNoTag = Struct.decode<ScoreReq>(bytesNoTag)
        assertEquals(reqNoTag, decodedNoTag)
        assertNull(decodedNoTag.primaryTag)

        // List encode/decode
        val listBytes = Struct.encodeList(listOf(req, reqNoTag))
        assertTrue(BlockVerifier.verify(listBytes).ok)
        assertEquals(listOf(req, reqNoTag), Struct.decodeList<ScoreReq>(listBytes))

        assertTypedStructAccess(req)

        // Unified schema-less reading + dynamic -> typed projection through Struct (zero DynamicStruct class!)
        val doc: Struct = Struct.open(bytes)
        assertEquals("ScoreReq", doc.structRoot().shapeName)
        assertEquals(req, Struct.decode<ScoreReq>(doc))
        assertEquals(doc.toJson(), Struct.decode<Struct>(bytes).toJson())
        assertContentEquals(bytes, Struct.encode(doc))
        assertEquals(42L, doc["userId"].asLong())
        assertEquals(1.5, doc["weight"].asDouble(), 1e-12)
        assertEquals("checkout-flow-long-string", doc["label"].asString())
        assertEquals(10, doc["count"].asInt())
        assertEquals(3, doc["tags"].size)
        assertEquals("verified", doc["tags"][1].asString())
        assertTrue(doc.has("primaryTag"))
        assertEquals("ScoreTag", doc["primaryTag"].shapeName)
        assertEquals("region", doc["primaryTag"]["key"].asString())
        assertEquals(7, doc["primaryTag"]["priority"].asInt())
        assertEquals(100.0, doc["scoresByRegion"]["in"].asDouble(), 1e-12)
        assertEquals(ScoreTier.GOLD.ordinal, doc["tier"].asInt())

        val docNoTag: Struct = Struct.open(bytesNoTag)
        assertFalse(docNoTag.has("primaryTag"))
        assertTrue(docNoTag["primaryTag"].isNull)

        val json = doc.toJson()
        assertTrue("\"label\":\"checkout-flow-long-string\"" in json, "Expected label in JSON: $json")
        assertTrue("\"priority\":7" in json, "Expected nested transitive ScoreTag in JSON: $json")
    }

    private fun assertTypedStructAccess(req: ScoreReq) {
        assertTrue(ScoreReq::class.java.isRecord, "ScoreReq : Struct must remain a real JVM @JvmRecord")
        assertEquals("checkout-flow-long-string", req["label"].asString())
        assertTrue(req.has("primaryTag"))
        assertEquals(7, req["primaryTag"]["priority"].asInt())
        assertTrue("\"label\":\"checkout-flow-long-string\"" in req.toJson())
    }

    @Test
    fun dynamicStructBuildsAndReadsArbitraryBlocksWithoutCompiledClasses() {
        val built: Struct = Struct.build("AdHocEvent") {
            i64("timestamp", 1700000000L)
            str("event", "purchase")
            f64("amount", 49.95)
            bool("ok", true)
            bytes("raw", byteArrayOf(1, 2, 3, 4))
            strList("labels", listOf("a", "long-label-beyond-12-bytes"))
            i64Map("counters", mapOf("hits" to 12L, "misses" to 1L))
            row("meta", "EventMeta") {
                str("env", "prod")
                optStr("note", null)
            }
        }

        assertTrue(BlockVerifier.verify(built.structBytes()).ok)
        val reopened: Struct = Struct.open(built.structBytes())
        assertEquals("AdHocEvent", reopened.structRoot().shapeName)
        assertEquals(1700000000L, reopened["timestamp"].asLong())
        assertEquals("purchase", reopened["event"].asString())
        assertEquals(49.95, reopened["amount"].asDouble(), 1e-12)
        assertTrue(reopened["ok"].asBoolean())
        assertContentEquals(byteArrayOf(1, 2, 3, 4), reopened["raw"].asBytes())
        assertEquals("long-label-beyond-12-bytes", reopened["labels"][1].asString())
        assertEquals(12L, reopened["counters"]["hits"].asLong())
        assertEquals("prod", reopened["meta"]["env"].asString())
        assertTrue(reopened["meta"]["note"].isNull)
        assertFalse(reopened["meta"].has("note"))
    }
}
