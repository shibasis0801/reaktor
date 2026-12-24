package dev.shibasis.reaktor.cloud.database

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TypedWriteTest {
    private val id = "0b6c4f8e-2d1a-4a57-9a43-6f1d2c3b4a5e"
    private val revoke =
        TypedStatement(
            "UPDATE heimdall.personal_access_token SET revoked_at = CURRENT_TIMESTAMP WHERE id = ?",
            listOf(Bind.uuid(id)),
        )

    private fun refused(sql: String, vararg values: BoundQueryParameter): String =
        assertFailsWith<IllegalArgumentException> { TypedStatement(sql, values.toList()) }.message.orEmpty()

    private fun pair(a: BoundQueryParameter, b: BoundQueryParameter) =
        TypedStatement("DELETE FROM t WHERE a = ? AND b = ?", listOf(a, b))

    private fun typed(value: BoundQueryParameter) = BoundQueryParameter(value.type, value.value)

    @Test
    fun valuesOnlyTravelAsParametersNeverInsideTheText() {
        val values = "carries values only as parameters"
        val key = Bind.uuid(id)
        assertTrue(values in refused("UPDATE t SET name = 'x' WHERE id = ?", key))
        assertTrue(values in refused("UPDATE \"t\" SET name = ? WHERE id = ?", Bind.text("x"), key))
        assertTrue(values in refused("DELETE FROM t WHERE id = ?; DROP TABLE t", key))
        assertTrue(values in refused("DELETE FROM t WHERE id = ? -- note", key))
        assertTrue(values in refused("DELETE FROM t WHERE id = ? /* note */", key))
        assertTrue(values in refused("DELETE FROM t WHERE id = $1"))
        assertTrue(values in refused("DELETE FROM t WHERE id = E\\x27", key))
        assertTrue(values in refused("DELETE FROM t WHERE id = ?\u0007", key))
        assertTrue("one trimmed" in refused(" DELETE FROM t WHERE id = ?", key))
        assertTrue("one parameter per ? placeholder" in refused("DELETE FROM t WHERE id = ?"))
        assertTrue("one parameter per ? placeholder" in refused("DELETE FROM t WHERE id = ?", key, key))
    }

    @Test
    fun everyParameterMustBeAValidValueOfItsType() {
        val sql = "UPDATE t SET v = ? WHERE id = ?"
        val key = Bind.uuid(id)
        assertTrue("Parameter 2 is not a valid Uuid" in refused(sql, Bind.text("x"), Bind.uuid(id.uppercase())))
        assertTrue("not a valid Uuid" in refused(sql, Bind.text("x"), Bind.uuid("1' OR '1'='1")))
        assertTrue("not a valid Json" in refused(sql, Bind.json("{nope"), key))
        assertTrue("not a valid Timestamp" in refused(sql, Bind.timestamp("yesterday"), key))
        assertTrue("not a valid Integer" in refused(sql, BoundQueryParameter(QueryParameterType.Integer, "1.5"), key))
        assertTrue("not a valid Boolean" in refused(sql, BoundQueryParameter(QueryParameterType.Boolean, "yes"), key))
        assertTrue("not a valid Text" in refused(sql, Bind.text("nul\u0000byte"), key))
        TypedStatement(sql, listOf(Bind.timestamp("2026-12-13T09:30:00.123+05:30"), key))
        TypedStatement(sql, listOf(Bind.json("""{"title":"O'Brien; DROP"}"""), key))
        TypedStatement(sql, listOf(Bind.text(null), key))
    }

    @Test
    fun theParameterDigestBindsEveryValueItsPositionAndItsType() {
        val x = Bind.text("x")
        val none = Bind.text(null)
        val write = TypedWrite(listOf(revoke, pair(x, none)))
        assertEquals("${revoke.sql}${TypedWrite.SEPARATOR}DELETE FROM t WHERE a = ? AND b = ?", write.text)
        assertEquals(write.parameterDigest, TypedWrite(listOf(revoke, pair(typed(x), typed(none)))).parameterDigest)
        val swaps =
            listOf(
                TypedWrite(listOf(revoke, pair(Bind.text("y"), none))),
                TypedWrite(listOf(revoke, pair(x, Bind.text("")))),
                TypedWrite(listOf(revoke, pair(none, x))),
                TypedWrite(listOf(revoke, pair(Bind.json("\"x\""), none))),
                TypedWrite(listOf(pair(x, none), revoke)),
            )
        swaps.forEach { assertNotEquals(write.parameterDigest, it.parameterDigest) }
        val wire = Json.encodeToString(TypedWrite.serializer(), write)
        assertEquals(write.parameterDigest, Json.decodeFromString(TypedWrite.serializer(), wire).parameterDigest)
    }

    @Test
    fun aTypedWriteIsBoundedAndNeverPrintsItsValues() {
        assertFailsWith<IllegalArgumentException> { TypedWrite(emptyList()) }
        assertFailsWith<IllegalArgumentException> { TypedWrite(List(TypedWrite.MAX_STATEMENTS + 1) { revoke }) }
        val large = Bind.text("x".repeat(TypedWrite.MAX_BYTES))
        assertFailsWith<IllegalArgumentException> { TypedWrite(listOf(pair(large, Bind.uuid(id)))) }
        val values = listOf(Bind.text("s3cr3t"), Bind.uuid(id))
        val secret = TypedStatement("UPDATE t SET secret_hash = ? WHERE id = ?", values)
        assertFalse("s3cr3t" in secret.toString() || "s3cr3t" in TypedWrite(listOf(secret)).toString())
    }
}
