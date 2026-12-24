package dev.shibasis.reaktor.security

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.core.ObjectStore
import dev.shibasis.reaktor.graph.consumes
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.actor.ActorDirective
import dev.shibasis.reaktor.actor.ActorNode
import dev.shibasis.reaktor.actor.Reply
import dev.shibasis.reaktor.actor.actorKey
import dev.shibasis.reaktor.portgraph.port.consumes
import dev.shibasis.reaktor.portgraph.port.provides
import dev.shibasis.reaktor.service.ServiceCall
import dev.shibasis.reaktor.service.ServiceExecutionPhase
import dev.shibasis.reaktor.service.ServiceSpan
import dev.shibasis.reaktor.service.SpanSink
import dev.shibasis.reaktor.service.TraceContext
import dev.shibasis.reaktor.service.contract.CallFailure
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.asCallFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

sealed interface SecurityCommand

private sealed interface SecurityRequest : SecurityCommand
private data class DeviceCommand(val reply: Reply<DeviceCryptoIdentity>) : SecurityRequest
private data class ReconcileCommand(val id: String, val members: Set<String>, val reply: Reply<ConversationSecurityState>) : SecurityRequest
private data class CommitCommand(val value: DirectoryCommit, val reply: Reply<Unit>) : SecurityRequest
private data class WelcomeCommand(val value: DirectoryWelcome, val reply: Reply<Unit>) : SecurityRequest
private data class SealCommand(val id: String, val envelope: ByteArray, val body: ByteArray, val circle: Boolean, val anonymous: Boolean, val reconcile: Boolean, val reply: Reply<SealedMessage>) : SecurityRequest
private data class OpenCommand(val id: String, val envelope: ByteArray, val sealed: SealedMessage, val circle: Boolean, val reply: Reply<OpenedMessage>) : SecurityRequest
private data class KeyRingCommand(val protection: PlatformSecretBox?, val reply: Reply<SealedSecret>) : SecurityRequest
private data class DrainWelcomesCommand(val reply: Reply<Int>) : SecurityRequest
private data class RevokeDeviceCommand(val reply: Reply<Unit>) : SecurityRequest
private data class ClearLocalStateCommand(val reply: Reply<Unit>) : SecurityRequest
private data object SettleOpened : SecurityCommand

private class Opening(val command: OpenCommand, val opened: OpenedMessage)

private const val PackageCheckInterval = 10L * 60 * 1000
private const val CredentialRenewLeadMs = 30L * 24 * 60 * 60 * 1000
private const val MaxAddsPerCommit = 16
private const val PackageRefillLowWater = 8
private const val PackageRefillTarget = 25
private const val UnjoinedCatchUpTtlMs = 5_000L
private const val NativeStatusInvalidArgument = 1
private const val NativeStatusCrypto = 2
private const val NativeStatusMls = 3
private const val NativeStatusStore = 4
private const val NativeStatusPolicy = 5
private const val NativeStatusUnknownGroup = 7

private class ReconcileBusyException(message: String) : IllegalStateException(message)

private fun OpenedMessage.wipe() {
    plaintext.fill(0)
    frankingKey.fill(0)
}

@Serializable
private data class PendingSecurityCommit(val publication: CommitPublication, val members: Set<String>)

@Serializable
private data class SecuritySavedState(
    val deviceId: String,
    @Serializable(with = CompactBytesSerializer::class)
    val snapshot: ByteArray,
    val credential: @Serializable(with = CompactBytesSerializer::class) ByteArray? = null,
    val packages: List<PublishedKeyPackage> = emptyList(),
    val lastResortPublished: Boolean = false,
    val pending: Map<String, PendingSecurityCommit> = emptyMap(),
    val welcomeAcks: Set<String> = emptySet(),
    val rotations: Map<String, Long> = emptyMap(),
    val joinedEpochs: Map<String, Long> = emptyMap(),
)

class SecurityNode(graph: Graph, private val telemetry: SpanSink? = null) : ActorNode<SecurityCommand>(graph, actorKey("security/device")) {
    private val session by consumes<SecuritySession>()
    private val secretBox by consumes<PlatformSecretBox>()
    private val store by consumes<ObjectStore>(name = "security-state")
    private val directory = SecureDirectoryApi()
    private val register by consumes(directory.register)
    private val publishPackages by consumes(directory.publishPackages)
    private val devices by consumes(directory.devices)
    private val claimPackages by consumes(directory.claimPackages)
    private val revoke by consumes(directory.revoke)
    private val publishCommit by consumes(directory.publishCommit)
    private val commits by consumes(directory.commits)
    private val groupInfo by consumes(directory.groupInfo)
    private val welcomes by consumes(directory.welcomes)
    private val consumeWelcomes by consumes(directory.consumeWelcomes)
    private val states = MutableStateFlow<Map<String, ConversationSecurityState>>(emptyMap())
    private var engine: SecurityEngine? = null
    private var saved: SecuritySavedState? = null
    private var recordId = ""
    private var recordAad = byteArrayOf()
    private var policy: EnginePolicy? = null
    private val opening = mutableListOf<Opening>()
    private var settling = false
    private var packagesCheckedAt: Long? = null
    private var lastPersistedMarker: String? = null
    private val unjoinedCatchUpAt = mutableMapOf<String, Long>()

    private fun SealedSecret.marker(): String =
        "$createdAtEpochMs:${nonce.size}:${ciphertext.size}:${nonce.contentHashCode()}:${ciphertext.contentHashCode()}"

    private fun ensureRecordIdentity() {
        if (recordId.isNotEmpty()) return
        val principal = session()
        policy = EnginePolicy(principal.tenantId, principal.appId, principal.authKeys.mapValues { it.value.copyOf() })
        recordId = json.encodeToString(listOf(principal.tenantId, principal.appId, principal.userId))
        recordAad = ("reaktor/security/device/v1:" + recordId).encodeToByteArray()
    }

    val security by provides<ReaktorSecurity>(object : ReaktorSecurity {
        override suspend fun device(): DeviceCryptoIdentity = ask { DeviceCommand(it) }
        override suspend fun reconcile(conversationId: String, members: Set<String>): ConversationSecurityState =
            ask { ReconcileCommand(conversationId, members.toSet(), it) }
        override suspend fun receive(commit: DirectoryCommit) { ask<Unit> { CommitCommand(commit, it) } }
        override suspend fun receive(welcome: DirectoryWelcome) { ask<Unit> { WelcomeCommand(welcome, it) } }
        override fun state(conversationId: String): Flow<ConversationSecurityState> =
            states.map { it[conversationId] ?: ConversationSecurityState(conversationId) }.distinctUntilChanged()
        override suspend fun seal(conversationId: String, envelope: ByteArray, plaintext: ByteArray, circleGame: Boolean, anonymous: Boolean, reconcile: Boolean): SealedMessage =
            ask { SealCommand(conversationId, envelope.copyOf(), plaintext.copyOf(), circleGame, anonymous, reconcile, it) }
        override suspend fun open(conversationId: String, envelope: ByteArray, sealed: SealedMessage, circleGame: Boolean): OpenedMessage =
            ask { OpenCommand(conversationId, envelope.copyOf(), sealed.copy(header = sealed.header.copyOf(), commitment = sealed.commitment.copyOf(), ciphertext = sealed.ciphertext.copyOf()), circleGame, it) }
        override suspend fun sealedKeyRing(protection: PlatformSecretBox?): SealedSecret = ask { KeyRingCommand(protection, it) }
        override suspend fun drainWelcomes(): Int = ask { DrainWelcomesCommand(it) }
        override suspend fun revokeDevice() { ask<Unit> { RevokeDeviceCommand(it) } }
        override suspend fun clearLocalState() { ask<Unit> { ClearLocalStateCommand(it) } }
    })

    override suspend fun receive(message: SecurityCommand) {
        ensureRecordIdentity()
        withSecurityProcessLock(recordId) {
            when (message) {
                SettleOpened -> observed("open.settle") { settle() }
                is SecurityRequest -> observed(when (message) {
                    is DeviceCommand -> "enrol"
                    is ReconcileCommand -> "reconcile"
                    is CommitCommand -> "commit.receive"
                    is WelcomeCommand -> "join"
                    is SealCommand -> "seal"
                    is OpenCommand -> "open"
                    is KeyRingCommand -> "key-ring"
                    is DrainWelcomesCommand -> "welcomes.drain"
                    is RevokeDeviceCommand -> "revoke"
                    is ClearLocalStateCommand -> "clear"
                }) { handle(message) }
            }
        }
    }

    private suspend fun handle(message: SecurityRequest) {
        if (message is ClearLocalStateCommand) {
            clearLocal()
            message.reply.complete(Unit)
            return
        }
        if (message is RevokeDeviceCommand) {
            revokeAndClear()
            message.reply.complete(Unit)
            return
        }
        val conversationId = messageConversationId(message)
        val previousState = conversationId?.let { states.value[it] }
        var authenticatingMessage = false
        try {
            initialize()
            val needsDeviceCheck = current().credential == null ||
                (message !is OpenCommand && message !is KeyRingCommand && message !is SealCommand)
            if (needsDeviceCheck) ensureDevice()
            when (message) {
                is DeviceCommand -> message.reply.complete(identity())
                is ReconcileCommand -> {
                    unjoinedCatchUpAt.remove(message.id)
                    message.reply.complete(reconcile(message.id, message.members))
                }
                is CommitCommand -> {
                    unjoinedCatchUpAt.remove(message.value.conversationId)
                    reconcile(message.value.conversationId, emptySet())
                    message.reply.complete(Unit)
                }
                is WelcomeCommand -> {
                    require(message.value.deviceId == current().deviceId)
                    unjoinedCatchUpAt.remove(message.value.conversationId)
                    reconcile(message.value.conversationId, emptySet())
                    message.reply.complete(Unit)
                }
                is DrainWelcomesCommand -> {
                    unjoinedCatchUpAt.clear()
                    message.reply.complete(joinWelcomes())
                }
                is SealCommand -> {
                    val fastReady = !message.reconcile &&
                        epoch(message.id) != null &&
                        states.value[message.id]?.health == ConversationHealth.Ready &&
                        current().pending[message.id] == null &&
                        now() - (current().rotations[message.id] ?: 0) < 7L * 24 * 60 * 60 * 1000
                    if (!fastReady) {
                        val state = reconcile(message.id, emptySet())
                        if (state.health != ConversationHealth.Ready || state.epoch == null) {
                            throw IllegalStateException("Conversation is not ready for encryption")
                        }
                    }
                    val result = crypto().seal(
                        message.id,
                        message.envelope,
                        message.body,
                        message.circle,
                        message.anonymous,
                    )
                    message.reply.complete(
                        SealedMessage(
                            crypto().epoch(message.id),
                            current().deviceId,
                            result.header,
                            result.commitment,
                            result.ciphertext,
                        ),
                    )
                }
                is OpenCommand -> {
                    catchUpBeforeOpen(message)
                    authenticatingMessage = true
                    val opened = decrypt(message)
                    authenticatingMessage = false
                    hold(Opening(message, opened))
                }
                is KeyRingCommand -> {
                    val bytes = crypto().exportKeyRing()
                    try {
                        message.reply.complete(
                            (message.protection ?: secretBox()).seal(
                                SecretRecordType.MlsGroupStateSnapshot,
                                recordId + ":key-ring",
                                bytes,
                                recordAad,
                            ),
                        )
                    } finally {
                        bytes.fill(0)
                    }
                }
                is RevokeDeviceCommand, is ClearLocalStateCommand -> Unit
            }
        } catch (error: Throwable) {
            val nativeUnavailable = error is NativeSecurityUnavailableException
            val readOnlyFailure = authenticatingMessage && error is NativeSecurityException
            var restored = true
            if (!readOnlyFailure && !nativeUnavailable) {
                try {
                    restoreDurable()
                } catch (restoreError: Throwable) {
                    restored = false
                    error.addSuppressed(restoreError)
                }
            }
            if (conversationId != null) {
                runCatchingCancellable {
                    val localEpoch = engine?.let { epoch(conversationId) }
                    val keepPreviousOpen = authenticatingMessage &&
                        restored &&
                        previousState?.epoch != null &&
                        previousState.epoch == localEpoch
                    val keepReadyOnTransientReconcile = restored &&
                        localEpoch != null &&
                        isReconcilePath(message) &&
                        isTransientReconcileError(error)
                    val health = when {
                        keepPreviousOpen -> previousState.health
                        keepReadyOnTransientReconcile -> ConversationHealth.Ready
                        else -> ConversationHealth.Failed
                    }
                    update(conversationId, health)
                }
            }
            throw error
        } finally {
            if (message is SealCommand) message.body.fill(0)
        }
    }

    private fun messageConversationId(message: SecurityRequest): String? = when (message) {
        is ReconcileCommand -> message.id
        is CommitCommand -> message.value.conversationId
        is WelcomeCommand -> message.value.conversationId
        is SealCommand -> message.id
        is OpenCommand -> message.id
        else -> null
    }

    private fun isReconcilePath(message: SecurityRequest): Boolean =
        message is ReconcileCommand || message is CommitCommand || message is WelcomeCommand

    private fun isTransientReconcileError(error: Throwable): Boolean =
        error is CancellationException || error is ReconcileBusyException || error.asCallFailure() != null

    private suspend fun catchUpBeforeOpen(message: OpenCommand) {
        if (epoch(message.id)?.let { it >= message.sealed.epoch } == true) return
        val lastUnjoined = unjoinedCatchUpAt[message.id]
        if (epoch(message.id) == null && lastUnjoined != null && now() - lastUnjoined < UnjoinedCatchUpTtlMs) {
            return
        }
        retryPending(message.id)
        catchUp(message.id)
        if (epoch(message.id) == null) {
            val info = runCatchingCancellable { groupInfo(message.id) }.getOrNull()
            if (info?.epoch != null && info.bytes != null) {
                runCatchingCancellable { reconcile(message.id, emptySet()) }
            }
        }
        if (epoch(message.id) == null) {
            unjoinedCatchUpAt[message.id] = now()
        } else {
            unjoinedCatchUpAt.remove(message.id)
        }
    }

    private suspend fun <T> observed(operation: String, outcome: (T) -> Int = { 200 }, block: suspend () -> T): T {
        val sink = telemetry ?: return block()
        val parent = currentCoroutineContext()[ServiceCall]
        val trace = parent?.trace?.child() ?: TraceContext.root()
        val started = Clock.System.now().toEpochMilliseconds()
        val elapsed = TimeSource.Monotonic.markNow()
        var status = 200
        var cause = ""
        return try {
            withContext(ServiceCall(trace, parent?.trace?.spanId, parent?.attributes.orEmpty())) { block() }.also { status = outcome(it) }
        } catch (error: Throwable) {
            status = when (error) {
                is CancellationException -> 499
                is CallFailure -> error.status
                else -> 500
            }
            cause = when (error) {
                is CancellationException -> "cancelled"
                is NativeSecurityException -> "native_${error.status}"
                is CallFailure -> "directory_${error.status}"
                else -> error::class.simpleName ?: "unknown"
            }
            throw error
        } finally {
            runCatching {
                sink.record(ServiceSpan(trace.traceId, trace.spanId, parent?.trace?.spanId.orEmpty(),
                    ServiceExecutionPhase.CLIENT, "reaktor-security", "reaktor.security", operation, started,
                    elapsed.elapsedNow().inWholeMicroseconds / 1000.0, status, node = id.toString(),
                    decisions = if (cause.isEmpty()) emptyMap() else mapOf("failure" to cause)))
            }
        }
    }

    private fun current() = checkNotNull(saved)
    private fun crypto() = checkNotNull(engine)
    private fun now() = Clock.System.now().toEpochMilliseconds()

    private suspend fun initialize() {
        ensureRecordIdentity()
        val principal = session()
        if (engine != null) {
            if (securityMultiProcessStorage) {
                val latest = store().state<SealedSecret>(recordId).refresh()?.value
                if (latest == null) {
                    resetLocalEngineState()
                    createFreshIdentity()
                    return
                }
                if (lastPersistedMarker != null && latest.marker() != lastPersistedMarker) {
                    restoreOrRecoverCorrupt(latest)
                }
            }
            return
        }
        if (principal.resetIdentity) store().delete(recordId)
        val sealed = store().state<SealedSecret>(recordId).refresh()?.value
        if (sealed == null) {
            createFreshIdentity()
        } else {
            restoreOrRecoverCorrupt(sealed)
        }
    }

    private suspend fun createFreshIdentity() {
        engine = SecurityEngineFactory.create(checkNotNull(policy))
        persist(SecuritySavedState(Uuid.random().toString(), byteArrayOf()))
    }

    private suspend fun restoreOrRecoverCorrupt(sealed: SealedSecret) {
        try {
            val bytes = secretBox().open(SecretRecordType.MlsDeviceIdentity, recordId, sealed, recordAad)
            val state = try {
                json.decodeFromString<SecuritySavedState>(bytes.decodeToString())
            } finally {
                bytes.fill(0)
            }
            val restored = try {
                SecurityEngineFactory.restore(state.snapshot, checkNotNull(policy))
            } catch (error: Throwable) {
                state.snapshot.fill(0)
                throw error
            }
            engine?.close()
            engine = restored
            saved?.snapshot?.fill(0)
            saved = state
            lastPersistedMarker = sealed.marker()
            announceJoined()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!isPermanentLocalCorruption(error)) throw error
            runCatchingCancellable { store().delete(recordId) }
            resetLocalEngineState()
            createFreshIdentity()
        }
    }

    private fun isPermanentLocalCorruption(error: Throwable): Boolean {
        var current: Throwable? = error
        repeat(5) {
            val item = current ?: return false
            val message = item.message.orEmpty()
            if (TransientStorageMarkers.any { message.contains(it, ignoreCase = true) }) return false
            if (item is SerializationException || item is IllegalArgumentException) return true
            if (item is NativeSecurityException && item.status in PermanentNativeStatuses) return true
            if (item::class.simpleName.orEmpty() in PermanentCryptoExceptions) return true
            if (PermanentCorruptionMarkers.any { message.contains(it, ignoreCase = true) }) return true
            current = item.cause
        }
        return false
    }

    private fun resetLocalEngineState() {
        val held = opening.toList()
        opening.clear()
        held.forEach {
            it.opened.wipe()
            it.command.reply.fail(IllegalStateException("Security state cleared"))
        }
        engine?.close()
        engine = null
        saved?.snapshot?.fill(0)
        saved = null
        packagesCheckedAt = null
        lastPersistedMarker = null
        unjoinedCatchUpAt.clear()
        states.value = emptyMap()
    }

    private suspend fun clearLocal() {
        resetLocalEngineState()
        if (recordId.isEmpty()) {
            runCatchingCancellable {
                val principal = session()
                recordId = json.encodeToString(listOf(principal.tenantId, principal.appId, principal.userId))
            }
        }
        if (recordId.isNotEmpty()) runCatchingCancellable { store().delete(recordId) }
        runCatchingCancellable { secretBox().deleteRoot() }
    }

    private suspend fun revokeAndClear() {
        val deviceId = saved?.takeIf { it.credential != null }?.deviceId ?: run {
            val principal = session()
            val id = json.encodeToString(listOf(principal.tenantId, principal.appId, principal.userId))
            val aad = ("reaktor/security/device/v1:" + id).encodeToByteArray()
            store().state<SealedSecret>(id).refresh()?.value?.let { sealed ->
                runCatchingCancellable {
                    val bytes = secretBox().open(SecretRecordType.MlsDeviceIdentity, id, sealed, aad)
                    try {
                        json.decodeFromString<SecuritySavedState>(bytes.decodeToString())
                            .takeIf { it.credential != null }?.deviceId
                    } finally {
                        bytes.fill(0)
                    }
                }.getOrNull()
            }
        }
        if (deviceId != null) {
            try { revoke(deviceId) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Throwable) {
                val failure = error.asCallFailure()
                if (failure !is Rejected || (failure.status != 403 && failure.status != 404)) throw error
            }
        }
        clearLocal()
    }

    private fun announceJoined() {
        val known = current().rotations.keys + current().joinedEpochs.keys
        known.filter { it !in states.value && runCatching { epoch(it) }.getOrNull() != null }
            .forEach { runCatching { update(it, ConversationHealth.Ready) } }
    }

    private suspend fun persist(next: SecuritySavedState = current()) {
        val snapshot = observed("state.snapshot") { crypto().snapshot() }
        if (next == saved && snapshot.contentEquals(next.snapshot)) {
            snapshot.fill(0)
            release()
            return
        }
        val state = next.copy(snapshot = snapshot)
        val bytes = observed("state.encode") { json.encodeToString(state).encodeToByteArray() }
        try {
            require(bytes.size <= 64 * 1024 * 1024)
            val sealed = observed("state.protect") {
                secretBox().seal(SecretRecordType.MlsDeviceIdentity, recordId, bytes, recordAad)
            }
            observed("state.write") { store().write(recordId, sealed) }
            lastPersistedMarker = sealed.marker()
            saved?.snapshot?.fill(0)
            saved = state
            release()
        } catch (error: Throwable) {
            state.snapshot.fill(0)
            throw error
        } finally { bytes.fill(0) }
    }

    private fun restoreDurable() {
        val held = opening.toList()
        opening.clear()
        held.forEach { it.opened.wipe() }
        engine?.close()
        engine = null
        try {
            saved?.let { engine = SecurityEngineFactory.restore(it.snapshot, checkNotNull(policy)) }
        } catch (error: Throwable) {
            held.forEach { it.command.reply.fail(error) }
            throw error
        }
        held.map { it.command }.forEach { command ->
            runCatching { decrypt(command) }
                .onSuccess { opening += Opening(command, it) }
                .onFailure { command.reply.fail(it) }
        }
    }

    private fun decrypt(message: OpenCommand): OpenedMessage {
        val opened = crypto().open(message.id, message.envelope,
            EngineSealed(message.sealed.header, message.sealed.commitment, message.sealed.ciphertext), message.circle)
        try {
            val sender = opened.credential.takeIf { it.isNotEmpty() }?.let(::readDeviceCredential)
            check(!opened.authenticated || sender?.deviceId?.value == message.sealed.senderDeviceId)
            return OpenedMessage(opened.plaintext, opened.frankingKey, sender, opened.authenticated, opened.duplicate)
        } catch (error: Throwable) {
            opened.plaintext.fill(0)
            opened.frankingKey.fill(0)
            throw error
        }
    }

    private suspend fun hold(held: Opening) {
        opening += held
        if (!settling) settling = trySend(SettleOpened)
        if (!settling) settle()
    }

    private suspend fun settle() {
        settling = false
        if (opening.isEmpty()) return
        if (engine == null || saved == null) {
            val held = opening.toList()
            opening.clear()
            held.forEach {
                it.opened.wipe()
                it.command.reply.fail(IllegalStateException("Security state cleared"))
            }
            return
        }
        try { persist() }
        catch (error: Throwable) {
            val held = opening.toList()
            opening.clear()
            held.forEach { it.opened.wipe() }
            try { restoreDurable() } catch (restoreError: Throwable) { error.addSuppressed(restoreError) }
            held.map { it.command.id }.distinct().forEach { runCatching { update(it, ConversationHealth.Failed) } }
            held.forEach { it.command.reply.fail(error) }
            throw error
        }
    }

    private fun release() {
        opening.forEach { if (!it.command.reply.complete(it.opened)) it.opened.wipe() }
        opening.clear()
    }

    private suspend fun ensureDevice() {
        val existingCredential = current().credential?.let { runCatching { readDeviceCredential(it) }.getOrNull() }
        val expiringSoon = existingCredential?.expiresAtEpochMs?.let { it - now() < CredentialRenewLeadMs } == true
        if (current().credential == null || expiringSoon) {
            val principal = session()
            val id = current().deviceId
            val registration = register(
                DeviceRegistration(id, crypto().publicKey(), 3, crypto().proveDevice(principal.userId, id)),
            )
            check(
                registration.deviceId == id &&
                    registration.userId == principal.userId &&
                    registration.signatureKey.contentEquals(crypto().publicKey()),
            )
            try {
                crypto().installCredential(registration.credential)
            } catch (error: Throwable) {
                if (current().credential == null) runCatchingCancellable { revoke(id) }
                throw error
            }
            val nextLastResortPublished = if (expiringSoon) false else current().lastResortPublished
            persist(
                current().copy(
                    credential = registration.credential.copyOf(),
                    lastResortPublished = nextLastResortPublished,
                ),
            )
            if (expiringSoon) packagesCheckedAt = null
        }
        if (current().packages.isNotEmpty()) flushPackages()
        checkKeyPackages()
        acknowledgeWelcomes()
    }

    private suspend fun checkKeyPackages() {
        val checked = packagesCheckedAt
        if (checked != null && now() - checked < PackageCheckInterval) return
        val count = publishPackages(KeyPackagePublication(current().deviceId, emptyList()))
        packagesCheckedAt = now()
        if (count < PackageRefillLowWater || !current().lastResortPublished) {
            val id = current().deviceId
            val reserve = if (current().lastResortPublished) {
                emptyList()
            } else {
                listOf(PublishedKeyPackage("$id:last-resort:${Uuid.random()}", crypto().lastResortKeyPackage(), true))
            }
            val regularCount = if (count < PackageRefillLowWater) {
                maxOf(0, PackageRefillTarget - count - reserve.size)
            } else {
                0
            }
            val packages = List(regularCount) {
                PublishedKeyPackage("$id:${Uuid.random()}", crypto().keyPackage())
            } + reserve
            if (packages.isNotEmpty()) {
                persist(current().copy(packages = packages))
                flushPackages()
            }
        }
    }

    private suspend fun flushPackages() {
        publishPackages(KeyPackagePublication(current().deviceId, current().packages))
        persist(current().copy(packages = emptyList(), lastResortPublished = current().lastResortPublished || current().packages.any { it.lastResort }))
    }

    private fun identity(): DeviceCryptoIdentity {
        val bytes = checkNotNull(current().credential).copyOf()
        val credential = readDeviceCredential(bytes)
        return DeviceCryptoIdentity(credential, bytes, credential.mlsSignaturePublicKey.fingerprint())
    }

    private fun epoch(id: String): Long? = try { crypto().epoch(id) }
    catch (error: NativeSecurityException) { if (error.status == NativeStatusUnknownGroup) null else throw error }

    private suspend fun retryPending(id: String): Boolean {
        val pending = current().pending[id] ?: return true
        crypto().setMembers(id, pending.members)
        val accepted = try { observed("commit", { if (it.accepted) 200 else 409 }) { publishCommit(pending.publication) } }
        catch (error: Throwable) {
            val failure = error.asCallFailure()
            if (failure is Rejected && failure.status == 409) {
                if (pending.publication.previousEpoch != null) {
                    crypto().discard(id)
                    persist(current().copy(pending = current().pending - id))
                    return false
                }
                val info = groupInfo(id)
                if (info.epoch == null && !info.activationReady) {
                    crypto().discard(id)
                    persist(current().copy(pending = current().pending - id))
                    return false
                }
            }
            if (failure is Rejected && (failure.status == 400 || failure.status == 403)) {
                crypto().discard(id)
                persist(current().copy(pending = current().pending - id))
                return false
            }
            throw error
        }
        if (accepted.accepted) {
            check(accepted.epoch == pending.publication.epoch)
            val joining = epoch(id) == null
            crypto().accept(id, pending.publication.commit)
            persist(current().copy(pending = current().pending - id, rotations = current().rotations + (id to now()),
                joinedEpochs = if (joining) current().joinedEpochs + (id to accepted.epoch) else current().joinedEpochs))
        } else {
            crypto().discard(id)
            persist(current().copy(pending = current().pending - id))
        }
        return accepted.accepted
    }

    private suspend fun publish(id: String, result: EngineCommit, added: Set<String>, removed: Set<String>, members: Set<String>) {
        val publication = CommitPublication(id, current().deviceId, (result.epoch - 1).takeIf { it > 0 }, result.epoch, result.commit, result.groupInfo,
            added, removed, (added - current().deviceId).map { device ->
                DirectoryWelcome(Uuid.random().toString(), device, id, result.epoch, result.welcome)
            })
        persist(current().copy(pending = current().pending + (id to PendingSecurityCommit(publication, members))))
        retryPending(id)
    }

    private suspend fun joinWelcomes(targetConversationId: String? = null): Int {
        val all = welcomes(current().deviceId)
        if (all.isEmpty()) return 0
        val grouped = all.groupBy { it.conversationId }
        val orderedConversations = if (targetConversationId != null && targetConversationId in grouped) {
            listOf(targetConversationId) + grouped.keys.filter { it != targetConversationId }
        } else {
            grouped.keys.toList()
        }
        var joinedCount = 0
        val ackIds = mutableSetOf<String>()
        val newRotations = mutableMapOf<String, Long>()
        val newJoinedEpochs = mutableMapOf<String, Long>()
        val joinedConversations = mutableListOf<String>()
        for (convId in orderedConversations) {
            val convWelcomes = grouped.getValue(convId).sortedByDescending { it.epoch }
            if (epoch(convId) != null) {
                ackIds += convWelcomes.map { it.id }
                continue
            }
            for (welcome in convWelcomes) {
                val applied = try {
                    require(welcome.members.isNotEmpty())
                    crypto().setMembers(convId, welcome.members)
                    crypto().join(convId, welcome.bytes)
                    check(crypto().epoch(convId) == welcome.epoch)
                    newRotations[convId] = now()
                    newJoinedEpochs[convId] = welcome.epoch
                    joinedConversations += convId
                    joinedCount++
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: NativeSecurityException) {
                    if (isDeterministicWelcomeFailure(error)) ackIds += welcome.id
                    false
                } catch (_: IllegalArgumentException) {
                    ackIds += welcome.id
                    false
                }
                if (applied) {
                    ackIds += convWelcomes.map { it.id }
                    break
                }
            }
        }
        if (joinedCount > 0 || ackIds.isNotEmpty()) {
            persist(
                current().copy(
                    rotations = current().rotations + newRotations,
                    joinedEpochs = current().joinedEpochs + newJoinedEpochs,
                    welcomeAcks = current().welcomeAcks + ackIds,
                ),
            )
        }
        if (joinedCount > 0) {
            packagesCheckedAt = null
            joinedConversations.forEach { convId ->
                unjoinedCatchUpAt.remove(convId)
                runCatchingCancellable { update(convId, ConversationHealth.Ready) }
            }
        }
        acknowledgeWelcomes()
        if (joinedCount > 0) {
            runCatchingCancellable { checkKeyPackages() }
        }
        return joinedCount
    }

    private fun isDeterministicWelcomeFailure(error: NativeSecurityException): Boolean =
        error.status != NativeStatusPolicy && error.status != NativeStatusStore

    private suspend fun acknowledgeWelcomes() {
        while (current().welcomeAcks.isNotEmpty()) {
            val ids = current().welcomeAcks.take(512).toSet()
            consumeWelcomes(WelcomeConsumption(current().deviceId, ids))
            persist(current().copy(welcomeAcks = current().welcomeAcks - ids))
        }
    }

    private suspend fun applyCommitBatch(id: String, startAfter: Long, batch: List<DirectoryCommit>): Boolean {
        if (batch.isEmpty()) return false
        var after = startAfter
        var progressed = false
        for (commit in batch) {
            require(
                commit.conversationId == id &&
                    commit.epoch == after + 1 &&
                    commit.members.isNotEmpty() &&
                    commit.roster.isNotEmpty(),
            )
            if (current().deviceId in commit.removed) {
                forgetAndResync(id)
                return false
            }
            if (commit.senderDeviceId == current().deviceId) {
                val pending = current().pending[id]
                val matchesPending = pending != null &&
                    pending.publication.epoch == commit.epoch &&
                    pending.publication.commit.contentEquals(commit.bytes)
                if (matchesPending) {
                    crypto().setMembers(id, commit.members)
                    crypto().accept(id, pending.publication.commit)
                    persist(
                        current().copy(
                            pending = current().pending - id,
                            rotations = current().rotations + (id to now()),
                        ),
                    )
                    after = commit.epoch
                    progressed = true
                    continue
                }
                forgetAndResync(id)
                return false
            }
            crypto().setMembers(id, commit.members)
            val processed = try {
                crypto().process(id, commit.bytes)
            } catch (error: NativeSecurityException) {
                if (error.status == NativeStatusMls) {
                    forgetAndResync(id)
                    return false
                }
                throw error
            }
            check(processed && crypto().epoch(id) == commit.epoch)
            check(crypto().roster(id).map { readDeviceCredential(it).deviceId.value }.toSet() == commit.roster)
            after = commit.epoch
            progressed = true
        }
        if (progressed) {
            persist(current().copy(rotations = current().rotations + (id to now())))
        }
        return batch.size >= 512
    }

    private suspend fun forgetAndResync(id: String) {
        crypto().forgetGroup(id)
        persist(current().copy(pending = current().pending - id))
        joinWelcomes(id)
    }

    private suspend fun catchUp(id: String) {
        if (epoch(id) == null) joinWelcomes(id)
        while (true) {
            val after = epoch(id) ?: return
            val batch = commits(CommitCursor(id, after))
            if (!applyCommitBatch(id, after, batch)) return
        }
    }

    private suspend fun reconcile(id: String, requestedMembers: Set<String>): ConversationSecurityState {
        require(id.isNotBlank() && id.length <= 256)
        if (epoch(id) == null) update(id, ConversationHealth.Reconciling)
        repeat(16) {
            retryPending(id)
            val startEpoch = epoch(id)
            val (info, desired) = if (startEpoch != null) {
                val (batch, fetchedInfo, fetchedDevices) = coroutineScope {
                    val commitsDeferred = async { commits(CommitCursor(id, startEpoch)) }
                    val infoDeferred = async { groupInfo(id) }
                    val devicesDeferred = async { devices(DirectoryLookup(id, emptySet())) }
                    Triple(commitsDeferred.await(), infoDeferred.await(), devicesDeferred.await())
                }
                if (applyCommitBatch(id, startEpoch, batch)) catchUp(id)
                fetchedInfo to fetchedDevices
            } else {
                catchUp(id)
                val fetchedInfo = groupInfo(id)
                if (epoch(id) == null && fetchedInfo.epoch == null && !fetchedInfo.activationReady)
                    return update(id, ConversationHealth.Waiting)
                fetchedInfo to devices(DirectoryLookup(id, emptySet()))
            }
            val desiredIds = desired.map { it.deviceId }.toSet()
            val members = desired.map { it.userId }.toSet()
            require(desiredIds.size == desired.size)
            if (current().deviceId !in desiredIds) {
                val revoked = try {
                    publishPackages(KeyPackagePublication(current().deviceId, emptyList()))
                    false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    error.asCallFailure().let { it is Rejected && it.status == 403 }
                }
                if (revoked) {
                    clearLocal()
                    initialize()
                    ensureDevice()
                    return@repeat
                }
                packagesCheckedAt = null
                ensureDevice()
                return@repeat
            }
            require(requestedMembers.isEmpty() || requestedMembers.containsAll(members))
            val localEpoch = epoch(id)
            if (localEpoch == null) {
                if (info.epoch == null) {
                    crypto().setMembers(id, members)
                    val targetIds = desiredIds - current().deviceId
                    val packages = if (targetIds.isEmpty()) emptyList() else
                        claimPackages(DirectoryLookup(id, emptySet(), targetIds)).filter { it.device.deviceId in targetIds }
                    if (packages.map { it.device.deviceId }.toSet() != targetIds) return@repeat
                    val result = crypto().prepareCreate(id, packages.map { it.bytes })
                    publish(id, result, desiredIds, emptySet(), members)
                } else {
                    val historical = info.members + members
                    require(info.members.isNotEmpty() && info.bytes != null)
                    crypto().setMembers(id, historical)
                    val result = crypto().prepareExternalJoin(id, info.bytes)
                    check(result.epoch == info.epoch + 1)
                    publish(id, result, setOf(current().deviceId), emptySet(), historical)
                }
                return@repeat
            }
            if (localEpoch != info.epoch) return@repeat
            val roster = crypto().roster(id).map(::readDeviceCredential)
            val oldIds = roster.map { it.deviceId.value }.toSet()
            val missing = desiredIds - oldIds
            val removed = oldIds - desiredIds
            crypto().setMembers(id, members)
            if (missing.isNotEmpty() || removed.isNotEmpty()) {
                val adding = if (missing.size > MaxAddsPerCommit) missing.sorted().take(MaxAddsPerCommit).toSet() else missing
                val packages = if (adding.isEmpty()) emptyList() else
                    claimPackages(DirectoryLookup(id, emptySet(), adding)).filter { it.device.deviceId in adding }
                if (packages.map { it.device.deviceId }.toSet() != adding) return@repeat
                val indices = roster.mapIndexedNotNull { index, device -> index.takeIf { device.deviceId.value in removed } }
                val result = crypto().prepareMembership(id, packages.map { it.bytes }, indices)
                publish(id, result, adding, removed, members)
                return@repeat
            }
            if (now() - (current().rotations[id] ?: 0) >= 7L * 24 * 60 * 60 * 1000) {
                publish(id, crypto().prepareRotate(id), emptySet(), emptySet(), members)
                return@repeat
            }
            if (opening.isNotEmpty()) persist()
            unjoinedCatchUpAt.remove(id)
            return update(id, ConversationHealth.Ready)
        }
        throw ReconcileBusyException("Conversation changed repeatedly; retry reconciliation")
    }

    private fun update(id: String, health: ConversationHealth): ConversationSecurityState {
        val epoch = engine?.let { epoch(id) }
        val roster = if (epoch == null) emptyList() else crypto().roster(id).map(::readDeviceCredential).map {
            SecureRosterDevice(it.userId.value, it.deviceId.value, it.mlsSignaturePublicKey.fingerprint())
        }
        val value = ConversationSecurityState(id, epoch, roster, health, saved?.joinedEpochs?.get(id))
        states.value = states.value + (id to value)
        return value
    }

    override suspend fun onFailure(message: SecurityCommand, error: Throwable): ActorDirective =
        if (error is NativeSecurityUnavailableException) ActorDirective.Resume else super.onFailure(message, error)

    override suspend fun postStop() {
        if (engine != null && saved != null && opening.isNotEmpty()) {
            runCatchingCancellable { settle() }
        }
        resetLocalEngineState()
    }

    private companion object {
        val PermanentNativeStatuses = setOf(
            NativeStatusInvalidArgument,
            NativeStatusCrypto,
            NativeStatusStore,
            NativeStatusPolicy,
        )
        val TransientStorageMarkers = listOf(
            "-25308",
            "InteractionNotAllowed",
            "UserNotAuthenticated",
            "ProviderException",
            "IOException",
            "IndexedDB",
            "SQLite",
            "OutOfMemory",
        )
        val PermanentCryptoExceptions = setOf(
            "AEADBadTagException",
            "BadPaddingException",
            "IllegalBlockSizeException",
            "KeyPermanentlyInvalidatedException",
            "InvalidKeyException",
            "UnrecoverableKeyException",
            "UnrecoverableEntryException",
            "OperationError",
            "DataError",
        )
        val PermanentCorruptionMarkers = listOf(
            "root key is unavailable",
            "tag mismatch",
            "decryption failed",
            "authentication failed",
            "operationerror",
            "unsupported or malformed",
            "key permanently invalidated",
        )
    }
}

