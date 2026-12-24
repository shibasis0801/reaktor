package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.telemetry.Crashlytics
import dev.shibasis.reaktor.telemetry.CrashlyticsAdapter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApplicationSessionTest {
    private val session = ApplicationSession({ storage }, { emptyList() })

    @Test fun anonymousInstallSurvivesSessionExpiryAndHasStablePendingOperations() {
        val now = 1_800_000_000_000L
        val original = AnonymousInstallIdentity.create(now)
        val saved = StoredSession("session", now, anonymous = original)
        val restored = kotlinx.serialization.json.Json.decodeFromString<StoredSession>(
            kotlinx.serialization.json.Json.encodeToString(StoredSession.serializer(), saved))
        assertFalse(restored.resumable(now + 31 * 60 * 1000, null))
        assertEquals(original, restored.anonymous)
        assertTrue(original.valid(now))
        assertNotEquals(original.id, original.firstOpenEventId)
        assertEquals(original.pendingLink("person"), restored.anonymous?.pendingLink("person"))
        assertEquals(original.pendingLink("person"), original.pendingLink("person"))
        assertEquals(null, original.copy(linkedPerson = "person").pendingLink("person"))
        kotlin.test.assertFailsWith<IllegalArgumentException> { original.copy(linkedPerson = "person").pendingLink("other") }
    }

    @Test fun signOutReplacesTheRandomInstallWithoutChangingItsEarlierFirstOpen() {
        session.setPerson("initial")
        session.setPerson(null)
        val original = session.currentAnonymousIdentity()
        try {
            session.setPerson("person")
            assertEquals(original.id, session.currentAnonymousIdentity().id)
            session.acknowledgeAnonymousLink(original.id, "person")
            session.acknowledgeAnonymousFirstOpen(original.id)
            assertEquals(original.firstOpenMillis, session.currentAnonymousIdentity().firstOpenMillis)
            session.setPerson(null)
            val replaced = session.currentAnonymousIdentity()
            assertNotEquals(original.id, replaced.id)
            assertNotEquals(original.firstOpenEventId, replaced.firstOpenEventId)
            assertNotEquals(original.linkEventId, replaced.linkEventId)
            assertTrue(replaced.valid(kotlin.time.Clock.System.now().toEpochMilliseconds()))
            assertFalse(replaced.firstOpenAccepted)
            assertEquals(null, replaced.linkedPerson)
        } finally {
            session.setPerson(null)
        }
    }

    @Test
    fun accountAndIdleBoundariesClearOldContextAndRotateIdentity() {
        val previous = Feature.Crashlytics
        val adapter = RecordingCrashlytics()
        Feature.Crashlytics = adapter
        try {
            session.setPerson(null)
            session.initializeDiagnostics(mapOf("reaktor.source_revision" to "revision", "reaktor.platform" to "test"))
            session.setEnvironment("dev")
            val initial = session.touch(1000)
            session.recordRoute("sign-in")
            assertEquals(initial, session.touch(2000))
            val afterIdle = session.touch(2000 + 31 * 60 * 1000)
            assertNotEquals(initial, afterIdle)
            assertEquals("", adapter.context["reaktor.route"])
            val signedOut = session.currentSessionId()
            session.setPerson("account-one")
            val firstAccount = session.currentSessionId()
            assertEquals(signedOut, firstAccount)
            session.recordRoute("profile")
            session.recordRoute("profile?email=private@example.invalid")
            assertFalse(adapter.logs.any { "private" in it })
            session.setPerson("account-two")
            assertNotEquals(firstAccount, session.currentSessionId())
            assertEquals("account-two", adapter.user)
            assertEquals("", adapter.context["reaktor.route"])
            val secondAccount = session.currentSessionId()
            session.setPerson(null)
            assertEquals(secondAccount, session.currentSessionId())
            assertEquals("", adapter.user)
            assertEquals("dev", adapter.context["reaktor.environment"])
            assertEquals("revision", adapter.context["reaktor.source_revision"])
        } finally {
            session.setPerson(null)
            Feature.Crashlytics = previous
        }
    }

    @Test
    fun aRestartWithinHalfAnHourKeepsTheSameSessionForTheSameAccount() {
        val saved = StoredSession("saved", 1_000_000, "account-one")
        assertTrue(saved.resumable(1_000_000 + 29 * 60 * 1000, "account-one"))
        assertTrue(saved.resumable(1_000_000 + 60_000, null))
        assertFalse(saved.resumable(1_000_000 + 31 * 60 * 1000, "account-one"))
        assertFalse(saved.resumable(1_000_000 + 60_000, "account-two"))
        assertFalse(saved.resumable(999_000, "account-one"))
        assertTrue(saved.copy(userId = null).resumable(1_000_000 + 60_000, "account-two"))
    }
}

private val storage = MemoryObjectDatabase().store("analytics_session")

private class RecordingCrashlytics : CrashlyticsAdapter<Unit>(Unit) {
    val context = mutableMapOf<String, String>()
    val logs = mutableListOf<String>()
    var user = ""
    override fun writeCustomKey(key: String, value: String) { context[key] = value }
    override fun recordException(throwable: Throwable) = Unit
    override fun log(message: String) { logs += message }
    override fun setUserId(userId: String) { user = userId }
}
