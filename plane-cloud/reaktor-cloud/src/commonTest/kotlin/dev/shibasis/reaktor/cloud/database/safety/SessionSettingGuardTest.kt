package dev.shibasis.reaktor.cloud.database.safety

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionSettingGuardTest {
    @Test
    fun sessionSettingsThatWouldPoisonAPooledBackendAreFound() {
        listOf(
            "SET default_transaction_read_only = on",
            "set search_path to app, public",
            "SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY",
            "SET ROLE reporting",
            "SET SESSION AUTHORIZATION operator",
            "RESET ALL",
            "DISCARD ALL",
            "PREPARE lookup AS SELECT 1",
            "LISTEN audit_events",
            "UPDATE notes SET seen = true WHERE id = 1; SET statement_timeout = 0",
            "/* preflight */ SET work_mem = '1GB'",
            "-- read only\nSET default_transaction_read_only = on",
        ).forEach { sql -> assertNotNull(SessionSettingGuard.violation(sql), sql) }
    }

    @Test
    fun transactionScopedSettingsPassBecauseTheyEndWithTheTransaction() {
        listOf(
            "SET LOCAL statement_timeout = 5000",
            "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE",
            "SET CONSTRAINTS ALL DEFERRED",
            "BEGIN READ ONLY; SELECT 1; COMMIT",
            "SELECT set_config('app.tenant', 'alpha', true)",
            "SELECT set_config('app.tenant', 'alpha', 'on')",
            "PREPARE TRANSACTION 'release-42'",
        ).forEach { sql -> assertNull(SessionSettingGuard.violation(sql), sql) }
    }

    @Test
    fun setKeywordsInsideOrdinaryStatementsAreNotSessionSettings() {
        listOf(
            "UPDATE users SET name = 'Ada' WHERE id = 7 RETURNING id",
            "INSERT INTO t (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET id = excluded.id",
            "ALTER TABLE t ALTER COLUMN c SET DEFAULT 0",
            "ALTER ROLE reporting SET statement_timeout = '5s'",
            "CREATE FUNCTION f() RETURNS int SECURITY DEFINER SET search_path = public " +
                "AS \$\$ SELECT 1 \$\$ LANGUAGE sql",
            "SELECT set FROM settings",
        ).forEach { sql -> assertNull(SessionSettingGuard.violation(sql), sql) }
    }

    @Test
    fun setConfigWithoutALiteralLocalFlagChangesTheSession() {
        listOf(
            "SELECT set_config('default_transaction_read_only', 'on', false)",
            "SELECT pg_catalog.set_config('search_path', 'app', FALSE)",
            "SELECT set_config('role', current_setting('app.owner'), coalesce(\$1, false))",
            "SELECT \"set_config\"('search_path', 'app')",
        ).forEach { sql -> assertNotNull(SessionSettingGuard.violation(sql), sql) }
    }

    @Test
    fun proceduralBodiesAreScannedButStringsAndCommentsAreData() {
        val doBlock = "DO \$\$ BEGIN SET search_path = app; END \$\$"
        val tagged = "DO \$fix\$ BEGIN PERFORM set_config('search_path', 'app', false); END \$fix\$"
        assertTrue(SessionSettingGuard.violation(doBlock).orEmpty().startsWith("SET SEARCH_PATH"))
        assertNotNull(SessionSettingGuard.violation(tagged))
        assertNull(SessionSettingGuard.violation("INSERT INTO notes (body) VALUES ('SET search_path = x')"))
        assertNull(SessionSettingGuard.violation("INSERT INTO notes (body) VALUES (E'it\\'s; SET role x')"))
        assertNull(SessionSettingGuard.violation("SELECT 1 /* SET search_path = x; */"))
        assertNull(SessionSettingGuard.violation("SELECT 1 -- ; SET search_path = x"))
    }

    @Test
    fun theReasonNamesTheSettingSoTheOperatorKnowsWhatToChange() {
        assertEquals(
            "SET DEFAULT_TRANSACTION_READ_ONLY changes the session",
            SessionSettingGuard.violation("SET default_transaction_read_only = on"),
        )
        assertEquals(
            "set_config without is_local = true changes the session",
            SessionSettingGuard.violation("select set_config('a', 'b', false)"),
        )
    }
}
