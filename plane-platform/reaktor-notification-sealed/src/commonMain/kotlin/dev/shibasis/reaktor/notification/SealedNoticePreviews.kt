package dev.shibasis.reaktor.notification

import dev.shibasis.reaktor.core.framework.Async
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.security.PlatformSecretBox
import dev.shibasis.reaktor.security.ReaktorSecurity
import dev.shibasis.reaktor.security.SealedKeyRing
import dev.shibasis.reaktor.security.SealedMessage
import dev.shibasis.reaktor.security.SealedSecret
import dev.shibasis.reaktor.security.SecretRecordType
import dev.shibasis.reaktor.security.SecuritySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64

/**
 * The keys that open sealed notices, kept on the device under [protection], and the person's
 * choice to hide previews. [read] and [write] are where the one sealed record lives: a file the
 * platform's factory picks (`AndroidSealedNoticePreviews`, `DarwinSealedNoticePreviews`).
 */
class SealedNoticePreviews(
    private val protection: PlatformSecretBox,
    private val read: () -> String?,
    private val write: (String?) -> Unit,
) : NoticePreviews {
    suspend fun activate(session: SecuritySession) = withContext(Dispatchers.Async) {
        lock.withLock {
            val readResult = runCatchingCancellable { read() }
            val raw = readResult.getOrNull()
            val previous = raw?.let { decode(it) }
            if (previous?.session?.samePrincipal(session) != true) {
                val defaultHidden = previous?.hidden ?: (readResult.isFailure || raw != null)
                save(PreviewRecord(session = session, hidden = defaultHidden))
            }
        }
    }

    suspend fun update(session: SecuritySession, security: ReaktorSecurity) = withContext(Dispatchers.Async) {
        lock.withLock {
            val previous = record()
            if (previous?.session?.samePrincipal(session) != true) return@withLock
            save(PreviewRecord(session, security.sealedKeyRing(protection), previous.hidden))
        }
    }

    private fun SecuritySession.samePrincipal(other: SecuritySession): Boolean =
        tenantId == other.tenantId && appId == other.appId && userId == other.userId

    override suspend fun clear() = withContext(Dispatchers.Async) {
        lock.withLock {
            val readResult = runCatchingCancellable { read() }
            val raw = readResult.getOrNull()
            val previous = raw?.let { decode(it) }
            write(null)
            if (previous != null || readResult.isFailure || raw != null) {
                val hidden = previous?.hidden ?: true
                runCatchingCancellable { save(PreviewRecord(hidden = hidden)) }
            }
            Unit
        }
    }

    override suspend fun hidden(): Boolean = withContext(Dispatchers.Async) {
        lock.withLock { record()?.hidden ?: true }
    }

    override suspend fun setHidden(hidden: Boolean) = withContext(Dispatchers.Async) {
        lock.withLock {
            save((record() ?: PreviewRecord()).copy(hidden = hidden))
        }
    }

    override suspend fun open(
        notice: SealedNotice,
        body: (SealedNotice, ByteArray) -> String?,
    ): String? = withContext(Dispatchers.Async) {
        runCatchingCancellable {
            if (notice.encode() == null) return@withContext null
            val saved = lock.withLock { record() } ?: return@withContext null
            if (saved.hidden) return@withContext null
            val session = saved.session ?: return@withContext null
            val keys = saved.keys ?: return@withContext null
            openWithKeys(session, keys, notice, body)
        }.getOrNull()
    }

    private suspend fun openWithKeys(
        session: SecuritySession,
        keys: SealedSecret,
        notice: SealedNotice,
        body: (SealedNotice, ByteArray) -> String?,
    ): String? {
        val reader = SealedKeyRing.restore(session, keys, protection)
        try {
            val sealed = SealedMessage(
                notice.epoch,
                notice.senderDeviceId,
                Base64.decode(notice.header),
                Base64.decode(notice.commitment),
                Base64.decode(notice.ciphertext),
            )
            val opened = reader.open(notice.conversationId, Base64.decode(notice.envelope), sealed)
            try {
                if (!opened.authenticated || opened.sender?.userId?.value != notice.senderUserId) return null
                return body(notice, opened.plaintext)?.takeIf { it.isNotBlank() && it.length <= 2048 }
            } finally {
                opened.plaintext.fill(0)
                opened.frankingKey.fill(0)
            }
        } finally {
            reader.close()
        }
    }

    private suspend fun record(): PreviewRecord? = runCatchingCancellable {
        val value = read() ?: return null
        decode(value)
    }.getOrNull()

    private suspend fun decode(value: String): PreviewRecord? = runCatchingCancellable {
        if (value.length > MaximumRecordBytes) return null
        val sealed = json.decodeFromString<SealedSecret>(value)
        val bytes = protection.open(SecretRecordType.MlsGroupStateSnapshot, RecordId, sealed, Aad)
        try {
            json.decodeFromString<PreviewRecord>(bytes.decodeToString())
        } finally {
            bytes.fill(0)
        }
    }.getOrNull()

    private suspend fun save(record: PreviewRecord) {
        val bytes = json.encodeToString(record).encodeToByteArray()
        try {
            require(bytes.size <= MaximumRecordBytes)
            val sealed = protection.seal(SecretRecordType.MlsGroupStateSnapshot, RecordId, bytes, Aad)
            val encoded = json.encodeToString(sealed)
            require(encoded.length <= MaximumRecordBytes)
            write(encoded)
        } finally {
            bytes.fill(0)
        }
    }

    @Serializable
    private data class PreviewRecord(
        val session: SecuritySession? = null,
        val keys: SealedSecret? = null,
        val hidden: Boolean = false,
    )

    private companion object {
        val lock = Mutex()
        val json = Json { ignoreUnknownKeys = true }
        const val RecordId = "reaktor/notification/previews/v1"
        val Aad = RecordId.encodeToByteArray()
        const val MaximumRecordBytes = 8 * 1024 * 1024
    }
}
