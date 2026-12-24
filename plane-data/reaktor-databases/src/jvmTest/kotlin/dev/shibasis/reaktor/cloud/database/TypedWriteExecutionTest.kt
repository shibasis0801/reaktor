package dev.shibasis.reaktor.cloud.database

import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.zip.CRC32
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TypedWriteExecutionTest {
    private val name = "O'Brien'); DROP TABLE tokens; --"

    private fun database(): Connection {
        val url = "jdbc:h2:mem:typed-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
        return DriverManager.getConnection(url).apply {
            val table = "CREATE TABLE tokens (id uuid PRIMARY KEY, name varchar(100), uses bigint, revoked boolean)"
            createStatement().use { it.execute(table) }
            autoCommit = false
        }
    }

    private fun Connection.count(where: String, vararg values: String): Int =
        prepareStatement("SELECT COUNT(*) FROM tokens WHERE $where").use { statement ->
            values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rows -> rows.next().let { rows.getInt(1) } }
        }

    private fun flag(value: Boolean) = BoundQueryParameter(QueryParameterType.Boolean, value.toString())

    private fun insert(id: UUID, name: String) =
        TypedStatement(
            "INSERT INTO tokens (id, name, uses, revoked) VALUES (?, ?, ?, ?)",
            listOf(
                Bind.uuid(id.toString()),
                Bind.text(name),
                BoundQueryParameter(QueryParameterType.Integer, "0"),
                flag(false),
            ),
        )

    @Test
    fun aTypedWriteBindsEveryParameterByTypeAndRunsInsideTheCallersTransaction() {
        database().use { connection ->
            val (first, second) = UUID.randomUUID() to UUID.randomUUID()
            val revoked = listOf(flag(true), Bind.uuid(first.toString()))
            val revoke = TypedStatement("UPDATE tokens SET revoked = ? WHERE id = ?", revoked)
            val write = TypedWrite(listOf(insert(first, name), insert(second, "ops"), revoke))
            val effect = write.executeOn(connection, 10, 5)
            assertEquals(3, effect.statements)
            assertEquals(3L, effect.affected)
            assertEquals(1, connection.count("name = ? AND revoked", name))
            connection.rollback()
            assertEquals(0, connection.count("TRUE"))
        }
    }

    @Test
    fun aTypedWriteRefusesAnAutoCommittingConnection() {
        database().use { connection ->
            connection.autoCommit = true
            val write = TypedWrite(listOf(insert(UUID.randomUUID(), "ops")))
            assertFailsWith<IllegalArgumentException> { write.executeOn(connection, 10, 5) }
            assertEquals(0, connection.count("TRUE"))
        }
    }

    @Test
    fun theCommonCrc32MatchesTheJdkForAnyText() {
        val random = Random(20261213)
        repeat(200) {
            val text = String(CharArray(random.nextInt(0, 300)) { random.nextInt(0x20, 0x2FFF).toChar() })
            val expected = CRC32().apply { update(text.encodeToByteArray()) }.value.toInt()
            assertEquals(expected, Crc32.of(text), text)
        }
    }
}
