package dev.shibasis.reaktor.cloudflare

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SqlRowTest {
    @Test fun jsonTextEncodesPresentColumnsAndAnswersNullForAbsentOnes() {
        val row = SqlRow(js("({ count: 2, tags: ['a', 'b'], gone: null })"))
        assertEquals(JsonPrimitive(2), Json.parseToJsonElement(row.jsonText("count")!!))
        assertEquals(JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))), Json.parseToJsonElement(row.jsonText("tags")!!))
        assertNull(row.jsonText("gone"))
        assertNull(row.jsonText("missing"))
    }
}
