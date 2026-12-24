package dev.shibasis.reaktor.conductor.message

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import dev.shibasis.reaktor.actor.ActorStateStore
import dev.shibasis.reaktor.conductor.workspace.digest
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.Origin
import dev.shibasis.reaktor.db.RawObject
import dev.shibasis.reaktor.db.VersionedWrite
import dev.shibasis.reaktor.db.WriteBatch
import dev.shibasis.reaktor.io.serialization.TextSerializer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer

data class RetentionPruneResult(
    val prunedMessages: Int = 0,
    val prunedReceipts: Int = 0,
    val prunedIndexes: Int = 0,
    val prunedChanges: Boolean = false,
    val vacuumed: Boolean = false,
)

class MessageStore(
    val database: ObjectDatabase,
    private val driver: SqlDriver? = null,
    private val tableName: String? = null,
) {
    val messages = database.store("conductor.messages")
    val receipts = database.store("conductor.message.receipts")
    private val meta = database.store("internal.message.meta")
    private val mailboxIndex = database.store("internal.message.mailbox")
    private val unreadIndex = database.store("internal.message.unread")
    private val threadIndex = database.store("internal.message.threads")
    private val threadRoots = database.store("internal.message.thread_roots")
    val events get() = database.events
    private val mailboxGate = Mutex()
    private val indexInitGate = Mutex()
    private val backfillGate = Mutex()
    private val pruneGate = Mutex()
    @Volatile private var indexesReady = false
    private var undeliveredMailboxes: MutableMap<String, MutableMap<String, MessageReceipt>>? = null
    private val safeTableName: String? = tableName?.takeIf { it.isNotEmpty() && it.all { ch -> ch.isLetterOrDigit() || ch == '_' } }

    internal val areIndexesReady: Boolean get() = indexesReady

    suspend fun get(id: String): Message? = messages.read<Message>(id)?.value
    suspend fun all(): List<Message> = messages.getAll<Message>().map { it.value }
    internal fun key(agent: String, id: String) = "${digest(agent)}/$id"
    suspend fun receipt(ref: MessageRef): MessageReceipt? = receipts.read<MessageReceipt>(key(ref.agent, ref.id))?.value

    internal suspend fun accept(value: Message): Message {
        val prior = get(value.id)
        if (prior != null) {
            require(prior.request == value.request) { "Message request id already has different content" }
            if (threadRoots.read<String>(prior.id) == null) {
                indexThread(prior)
            }
            return prior
        }
        val textSerializer = database.objectSerializer as? TextSerializer
        if (textSerializer != null) {
            val rootId = if (value.request.replyTo == null) value.id else resolveThreadRoot(value)
            val batch = WriteBatch(
                listOf(
                    VersionedWrite(
                        storeName = messages.storeName,
                        key = value.id,
                        payload = textSerializer.serialize(Message.serializer(), value),
                        expectedVersion = null,
                    ),
                    VersionedWrite(
                        storeName = threadRoots.storeName,
                        key = value.id,
                        payload = textSerializer.serialize(String.serializer(), rootId),
                        expectedVersion = null,
                    ),
                    VersionedWrite(
                        storeName = threadIndex.storeName,
                        key = threadKey(rootId, value.sentAt, value.id),
                        payload = textSerializer.serialize(String.serializer(), value.id),
                        expectedVersion = null,
                    ),
                ),
            )
            val committed = try {
                database.commit(batch)
            } catch (_: UnsupportedOperationException) {
                false
            }
            if (committed) return value
        }
        if (database.compareAndSet(messages.storeName, value.id, null, value, Message.serializer())) {
            indexThread(value)
            return value
        }
        return requireNotNull(get(value.id)).also {
            require(it.request == value.request)
            if (threadRoots.read<String>(it.id) == null) {
                indexThread(it)
            }
        }
    }

    suspend fun inbox(query: InboxQuery): List<ReceivedMessage> = page(query).items

    suspend fun page(query: InboxQuery): InboxPage {
        val ready = checkIndexesReady()
        val anchor = query.after?.let { id ->
            requireNotNull(receipt(MessageRef(query.agent, id))) { "Unknown mailbox continuation" }
            requireNotNull(get(id)) { "Unknown mailbox continuation" }
        }
        if (!ready) {
            return pageFromReceipts(query, anchor)
        }
        val hash = digest(query.agent)
        val indexStore = if (query.unreadOnly) unreadIndex else mailboxIndex
        var fromKey = if (anchor == null) {
            "$hash/"
        } else {
            "${mailboxKey(query.agent, anchor.sentAt, anchor.id)}$KEY_AFTER_SUFFIX"
        }
        val untilKey = "${hash}0"
        val needed = query.limit + 1
        val values = ArrayList<ReceivedMessage>(needed)
        val batchSize = maxOf(needed, MIN_INDEX_BATCH)
        while (values.size < needed) {
            val entries = indexStore.getRange<String>(from = fromKey, until = untilKey, limit = batchSize)
            if (entries.isEmpty()) break
            val candidateIds = entries.map { it.value }.distinct()
            val receiptsById = batchGetReceipts(query.agent, candidateIds)
            val staleUnreadKeys = ArrayList<String>()
            val validMessageIds = ArrayList<String>(candidateIds.size)
            for (entry in entries) {
                val messageId = entry.value
                val receipt = receiptsById[messageId]
                if (receipt == null || (query.unreadOnly && receipt.readAt != null)) {
                    if (query.unreadOnly && receipt?.readAt != null) {
                        staleUnreadKeys.add(entry.key)
                    }
                    continue
                }
                validMessageIds.add(messageId)
            }
            if (staleUnreadKeys.isNotEmpty()) {
                runCatching { database.deleteAll(unreadIndex.storeName, staleUnreadKeys) }
            }
            val messagesById = if (validMessageIds.isNotEmpty()) batchGetMessages(validMessageIds.distinct()) else emptyMap()
            for (entry in entries) {
                val messageId = entry.value
                val receipt = receiptsById[messageId] ?: continue
                if (query.unreadOnly && receipt.readAt != null) continue
                val message = messagesById[messageId] ?: continue
                if (anchor != null && (message.sentAt < anchor.sentAt || (message.sentAt == anchor.sentAt && message.id <= anchor.id))) {
                    continue
                }
                values.add(ReceivedMessage(message, receipt))
                if (values.size >= needed) break
            }
            if (entries.size < batchSize) break
            fromKey = "${entries.last().key}$KEY_AFTER_SUFFIX"
        }
        val items = values.take(query.limit)
        return InboxPage(items, items.lastOrNull()?.message?.id?.takeIf { values.size > query.limit })
    }

    private suspend fun pageFromReceipts(query: InboxQuery, anchor: Message?): InboxPage {
        val hash = digest(query.agent)
        var cursor: String? = "$hash/"
        val untilKey = "${hash}0"
        val matchingReceipts = ArrayList<MessageReceipt>()
        while (true) {
            val batch = receipts.getRange<MessageReceipt>(from = cursor, until = untilKey, limit = INDEX_BATCH_SIZE)
            if (batch.isEmpty()) break
            for (entry in batch) {
                val receipt = entry.value
                if (!query.unreadOnly || receipt.readAt == null) {
                    matchingReceipts.add(receipt)
                }
            }
            if (batch.size < INDEX_BATCH_SIZE) break
            cursor = "${batch.last().key}$KEY_AFTER_SUFFIX"
        }
        if (matchingReceipts.isEmpty()) return InboxPage(emptyList(), null)
        val messagesById = batchGetMessages(matchingReceipts.map { it.message }.distinct())
        val ordered = ArrayList<ReceivedMessage>(matchingReceipts.size)
        for (receipt in matchingReceipts) {
            val message = messagesById[receipt.message] ?: continue
            if (anchor != null && (message.sentAt < anchor.sentAt || (message.sentAt == anchor.sentAt && message.id <= anchor.id))) {
                continue
            }
            ordered.add(ReceivedMessage(message, receipt))
        }
        ordered.sortWith(compareBy<ReceivedMessage> { it.message.sentAt }.thenBy { it.message.id })
        val items = ordered.take(query.limit)
        return InboxPage(items, items.lastOrNull()?.message?.id?.takeIf { ordered.size > query.limit })
    }

    suspend fun thread(rootMessage: Message, agent: String): List<Message> {
        val ready = checkIndexesReady()
        val rootId = resolveThreadRoot(rootMessage)
        if (!ready) {
            return threadFromMessages(rootMessage, rootId, agent)
        }
        val entries = threadIndex.getRange<String>(from = "$rootId/", until = "${rootId}0")
        val ids = LinkedHashSet<String>(entries.size + 1)
        for (entry in entries) ids.add(entry.value)
        val messagesById = batchGetMessages(ids)
        val resolved = ArrayList<Message>(ids.size)
        val seenIds = HashSet<String>(ids.size)
        for (id in ids) {
            val message = messagesById[id] ?: continue
            if (message.request.from == agent || agent in message.recipients) {
                if (seenIds.add(id)) resolved.add(message)
            }
        }
        if (seenIds.add(rootMessage.id) && (rootMessage.request.from == agent || agent in rootMessage.recipients)) {
            resolved.add(rootMessage)
        }
        return resolved.sortedWith(compareBy<Message> { it.sentAt }.thenBy { it.id })
    }

    private suspend fun threadFromMessages(rootMessage: Message, rootId: String, agent: String): List<Message> {
        val replyParent = HashMap<String, String?>()
        val readable = ArrayList<Message>()
        var cursor: String? = null
        while (true) {
            val batch = messages.getRange<Message>(from = cursor, limit = INDEX_BATCH_SIZE)
            if (batch.isEmpty()) break
            for (entry in batch) {
                val message = entry.value
                replyParent[message.id] = message.request.replyTo
                if (message.request.from == agent || agent in message.recipients) {
                    readable.add(message)
                }
            }
            if (batch.size < INDEX_BATCH_SIZE) break
            cursor = "${batch.last().key}$KEY_AFTER_SUFFIX"
        }
        val rootById = HashMap<String, String>()
        val resolved = ArrayList<Message>()
        val seenIds = HashSet<String>()
        for (message in readable) {
            if (computeRootId(message.id, replyParent, rootById) == rootId && seenIds.add(message.id)) {
                resolved.add(message)
            }
        }
        if (seenIds.add(rootMessage.id) && (rootMessage.request.from == agent || agent in rootMessage.recipients)) {
            resolved.add(rootMessage)
        }
        return resolved.sortedWith(compareBy<Message> { it.sentAt }.thenBy { it.id })
    }

    suspend fun unreceipted(): List<MessageRef> {
        val watermark = meta.read<Long>(RECONCILED_AT_KEY)?.value
        val sinceMillis = if (watermark != null) {
            (watermark - RECONCILE_SKEW_MILLIS).coerceAtLeast(0L)
        } else {
            (System.currentTimeMillis() - INITIAL_RECONCILE_LOOKBACK_MILLIS).coerceAtLeast(0L)
        }
        val recentMessageIds = database.keysUpdatedAfterOrNull(messages.storeName, sinceMillis)
        if (recentMessageIds != null) {
            if (recentMessageIds.isEmpty()) return emptyList()
            val messagesById = batchGetMessages(recentMessageIds.distinct())
            val neededReceiptKeys = ArrayList<String>()
            val candidateRefs = ArrayList<Pair<String, MessageRef>>()
            for (message in messagesById.values) {
                for (recipient in message.recipients) {
                    val receiptKey = key(recipient, message.id)
                    neededReceiptKeys.add(receiptKey)
                    candidateRefs.add(receiptKey to MessageRef(recipient, message.id))
                }
            }
            if (candidateRefs.isEmpty()) return emptyList()
            val existingReceipts = batchGetByKeys(receipts.storeName, neededReceiptKeys.distinct(), MessageReceipt.serializer()) {
                receipts.read<MessageReceipt>(it)?.value
            }
            val missing = ArrayList<MessageRef>()
            for ((receiptKey, ref) in candidateRefs) {
                if (receiptKey !in existingReceipts) {
                    missing.add(ref)
                }
            }
            return missing
        }
        val sent = all()
        val held = HashMap<String, HashSet<String>>()
        receipts.getAll<MessageReceipt>().forEach { entry ->
            held.getOrPut(entry.value.agent) { HashSet() }.add(entry.value.message)
        }
        return sent.flatMap { message ->
            message.recipients.filter { held[it]?.contains(message.id) != true }.map { MessageRef(it, message.id) }
        }
    }

    internal suspend fun markReconciled(atMillis: Long = System.currentTimeMillis()) {
        meta.write(RECONCILED_AT_KEY, atMillis)
    }

    suspend fun undelivered(): Set<String> = mailboxGate.withLock {
        ensureUndelivered().keys.toSet()
    }

    suspend fun undeliveredReceipts(agent: String): List<MessageReceipt> = mailboxGate.withLock {
        ensureUndelivered()[agent]?.values?.toList().orEmpty()
    }

    private suspend fun checkIndexesReady(): Boolean {
        if (indexesReady) return true
        return indexInitGate.withLock {
            if (indexesReady) return@withLock true
            if (meta.read<Int>(INDEX_VERSION_KEY)?.value == CURRENT_INDEX_VERSION) {
                indexesReady = true
                return@withLock true
            }
            val hasAnyMessage = messages.getRange<Message>(limit = 1).isNotEmpty()
            val hasAnyReceipt = !hasAnyMessage && receipts.getRange<MessageReceipt>(limit = 1).isNotEmpty()
            if (!hasAnyMessage && !hasAnyReceipt) {
                meta.write(INDEX_VERSION_KEY, CURRENT_INDEX_VERSION)
                indexesReady = true
                return@withLock true
            }
            false
        }
    }

    internal suspend fun backfillIndexesInBackground() {
        if (checkIndexesReady()) return
        backfillGate.withLock {
            if (indexesReady) return
            if (meta.read<Int>(INDEX_VERSION_KEY)?.value == CURRENT_INDEX_VERSION) {
                indexesReady = true
                return
            }
            val replyParent = HashMap<String, String?>()
            val sentAtById = HashMap<String, Long>()
            var msgCursor: String? = null
            while (true) {
                currentCoroutineContext().ensureActive()
                val batch = messages.getRange<Message>(from = msgCursor, limit = INDEX_BATCH_SIZE)
                if (batch.isEmpty()) break
                for (entry in batch) {
                    val message = entry.value
                    replyParent[message.id] = message.request.replyTo
                    sentAtById[message.id] = message.sentAt
                }
                if (batch.size < INDEX_BATCH_SIZE) break
                msgCursor = "${batch.last().key}$KEY_AFTER_SUFFIX"
                yield()
            }

            val rootById = HashMap<String, String>(replyParent.size)
            val pendingBatch = ArrayList<Pair<String, Pair<String, String>>>(INDEX_BATCH_SIZE)
            for ((id, sentAt) in sentAtById) {
                currentCoroutineContext().ensureActive()
                val rootId = computeRootId(id, replyParent, rootById)
                pendingBatch.add(threadRoots.storeName to (id to rootId))
                pendingBatch.add(threadIndex.storeName to (threadKey(rootId, sentAt, id) to id))
                if (pendingBatch.size >= INDEX_BATCH_SIZE) {
                    flushIndexBatch(pendingBatch)
                    pendingBatch.clear()
                    delay(INDEX_BATCH_YIELD_MILLIS)
                }
            }
            if (pendingBatch.isNotEmpty()) {
                flushIndexBatch(pendingBatch)
                pendingBatch.clear()
                yield()
            }

            var receiptCursor: String? = null
            while (true) {
                currentCoroutineContext().ensureActive()
                val batch = receipts.getRange<MessageReceipt>(from = receiptCursor, limit = INDEX_BATCH_SIZE)
                if (batch.isEmpty()) break
                for (entry in batch) {
                    val receipt = entry.value
                    val sentAt = sentAtById[receipt.message] ?: continue
                    val idxKey = mailboxKey(receipt.agent, sentAt, receipt.message)
                    pendingBatch.add(mailboxIndex.storeName to (idxKey to receipt.message))
                    if (receipt.readAt == null) {
                        pendingBatch.add(unreadIndex.storeName to (idxKey to receipt.message))
                    }
                    if (pendingBatch.size >= INDEX_BATCH_SIZE) {
                        flushIndexBatch(pendingBatch)
                        pendingBatch.clear()
                        delay(INDEX_BATCH_YIELD_MILLIS)
                    }
                }
                if (pendingBatch.isNotEmpty()) {
                    flushIndexBatch(pendingBatch)
                    pendingBatch.clear()
                }
                if (batch.size < INDEX_BATCH_SIZE) break
                receiptCursor = "${batch.last().key}$KEY_AFTER_SUFFIX"
                delay(INDEX_BATCH_YIELD_MILLIS)
            }

            currentCoroutineContext().ensureActive()
            meta.write(INDEX_VERSION_KEY, CURRENT_INDEX_VERSION)
            indexesReady = true
        }
    }

    private suspend fun flushIndexBatch(items: List<Pair<String, Pair<String, String>>>) {
        if (items.isEmpty()) return
        val serializer = database.objectSerializer as? TextSerializer
        if (serializer != null) {
            val now = System.currentTimeMillis()
            val raw = items.map { (storeName, pair) ->
                RawObject(
                    key = pair.first,
                    storeName = storeName,
                    payload = serializer.serialize(String.serializer(), pair.second),
                    createdAt = now,
                    updatedAt = now,
                )
            }
            try {
                database.importRaw(raw, Origin.Migration)
                return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: UnsupportedOperationException) {
                // Fall back to per-row writes on backends without raw import.
            }
        }
        for ((storeName, pair) in items) {
            database.put(storeName, pair.first, pair.second, String.serializer(), Origin.Migration)
        }
    }

    suspend fun pruneRetention(
        nowMillis: Long = System.currentTimeMillis(),
        preemptRetentionMillis: Long = PREEMPT_RETENTION_MILLIS,
        deadReceiptRetentionMillis: Long = DEAD_RECEIPT_RETENTION_MILLIS,
        readReceiptRetentionMillis: Long = READ_RECEIPT_RETENTION_MILLIS,
        messageRetentionMillis: Long = MESSAGE_RETENTION_MILLIS,
        changeRetentionMillis: Long = CHANGE_JOURNAL_RETENTION_MILLIS,
        maxRowsPerPass: Int = PRUNE_BATCH_LIMIT,
    ): RetentionPruneResult = pruneGate.withLock {
        val preemptCutoff = nowMillis - preemptRetentionMillis
        val deadCutoff = nowMillis - deadReceiptRetentionMillis
        val readCutoff = nowMillis - readReceiptRetentionMillis
        val messageCutoff = nowMillis - messageRetentionMillis

        val messageIdsToDelete = LinkedHashSet<String>()
        val receiptKeysToDelete = LinkedHashSet<String>()
        val mailboxKeysToDelete = LinkedHashSet<String>()
        val unreadKeysToDelete = LinkedHashSet<String>()
        val threadRootKeysToDelete = LinkedHashSet<String>()
        val threadIndexKeysToDelete = LinkedHashSet<String>()

        var msgCursor: String? = null
        while (messageIdsToDelete.size + receiptKeysToDelete.size < maxRowsPerPass) {
            currentCoroutineContext().ensureActive()
            val batch = messages.getRange<Message>(from = msgCursor, limit = INDEX_BATCH_SIZE)
            if (batch.isEmpty()) break
            for (entry in batch) {
                if (messageIdsToDelete.size + receiptKeysToDelete.size >= maxRowsPerPass) break
                val msg = entry.value
                val isPreempt = msg.request.kind == MessageKind.Preempt || msg.request.requestId.startsWith("preempt:")
                val isExpiredPreempt = isPreempt && msg.sentAt < preemptCutoff
                val isAncientMessage = msg.sentAt < messageCutoff
                if (!isExpiredPreempt && !isAncientMessage) continue

                val receiptKeys = msg.recipients.map { key(it, msg.id) }
                val existing = batchGetByKeys(receipts.storeName, receiptKeys, MessageReceipt.serializer()) {
                    receipts.read<MessageReceipt>(it)?.value
                }
                if (isExpiredPreempt) {
                    messageIdsToDelete.add(msg.id)
                    threadRootKeysToDelete.add(msg.id)
                    val rootId = threadRoots.read<String>(msg.id)?.value ?: msg.id
                    threadIndexKeysToDelete.add(threadKey(rootId, msg.sentAt, msg.id))
                    for (recipient in msg.recipients) {
                        val rKey = key(recipient, msg.id)
                        if (rKey in existing) receiptKeysToDelete.add(rKey)
                        val idxKey = mailboxKey(recipient, msg.sentAt, msg.id)
                        mailboxKeysToDelete.add(idxKey)
                        unreadKeysToDelete.add(idxKey)
                    }
                } else if (isAncientMessage) {
                    var hasLiveUnread = false
                    for (recipient in msg.recipients) {
                        val rKey = key(recipient, msg.id)
                        val receipt = existing[rKey] ?: continue
                        val expiredRead = receipt.readAt != null && receipt.readAt < readCutoff
                        val expiredDead = receipt.deliveredAt == null &&
                            receipt.attempts >= MAX_DELIVERY_ATTEMPTS &&
                            (receipt.lastAttemptAt ?: msg.sentAt) < deadCutoff
                        if (expiredRead || expiredDead) {
                            receiptKeysToDelete.add(rKey)
                            val idxKey = mailboxKey(recipient, msg.sentAt, msg.id)
                            mailboxKeysToDelete.add(idxKey)
                            unreadKeysToDelete.add(idxKey)
                        } else {
                            hasLiveUnread = true
                        }
                    }
                    if (!hasLiveUnread) {
                        messageIdsToDelete.add(msg.id)
                        threadRootKeysToDelete.add(msg.id)
                        val rootId = threadRoots.read<String>(msg.id)?.value ?: msg.id
                        threadIndexKeysToDelete.add(threadKey(rootId, msg.sentAt, msg.id))
                    }
                }
            }
            if (batch.size < INDEX_BATCH_SIZE) break
            msgCursor = "${batch.last().key}$KEY_AFTER_SUFFIX"
            yield()
        }

        var receiptCursor: String? = null
        while (receiptKeysToDelete.size < maxRowsPerPass) {
            currentCoroutineContext().ensureActive()
            val batch = receipts.getRange<MessageReceipt>(from = receiptCursor, limit = INDEX_BATCH_SIZE)
            if (batch.isEmpty()) break
            for (entry in batch) {
                if (receiptKeysToDelete.size >= maxRowsPerPass) break
                if (entry.key in receiptKeysToDelete) continue
                val receipt = entry.value
                val expiredDead = receipt.deliveredAt == null &&
                    receipt.attempts >= MAX_DELIVERY_ATTEMPTS &&
                    (receipt.lastAttemptAt ?: entry.updatedAt) < deadCutoff
                val expiredRead = receipt.readAt != null && receipt.readAt < readCutoff
                if (expiredDead || expiredRead) {
                    receiptKeysToDelete.add(entry.key)
                    val msg = get(receipt.message)
                    if (msg != null) {
                        val idxKey = mailboxKey(receipt.agent, msg.sentAt, msg.id)
                        mailboxKeysToDelete.add(idxKey)
                        unreadKeysToDelete.add(idxKey)
                    }
                }
            }
            if (batch.size < INDEX_BATCH_SIZE) break
            receiptCursor = "${batch.last().key}$KEY_AFTER_SUFFIX"
            yield()
        }

        deleteInChunks(receipts.storeName, receiptKeysToDelete)
        deleteInChunks(messages.storeName, messageIdsToDelete)
        deleteInChunks(mailboxIndex.storeName, mailboxKeysToDelete)
        deleteInChunks(unreadIndex.storeName, unreadKeysToDelete)
        deleteInChunks(threadRoots.storeName, threadRootKeysToDelete)
        deleteInChunks(threadIndex.storeName, threadIndexKeysToDelete)

        if (receiptKeysToDelete.isNotEmpty()) {
            remember(null)
        }

        val changeCutoff = nowMillis - changeRetentionMillis
        var prunedChanges = false
        for (storeName in listOf(messages.storeName, receipts.storeName)) {
            val ok = try {
                database.pruneChanges(storeName, Long.MAX_VALUE / 2, changeCutoff)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (ok) prunedChanges = true
        }

        val vacuumed = runIncrementalVacuum()
        RetentionPruneResult(
            prunedMessages = messageIdsToDelete.size,
            prunedReceipts = receiptKeysToDelete.size,
            prunedIndexes = mailboxKeysToDelete.size + unreadKeysToDelete.size + threadRootKeysToDelete.size + threadIndexKeysToDelete.size,
            prunedChanges = prunedChanges,
            vacuumed = vacuumed,
        )
    }

    private suspend fun deleteInChunks(storeName: String, keys: Collection<String>) {
        if (keys.isEmpty()) return
        for (chunk in keys.chunked(INDEX_BATCH_SIZE)) {
            currentCoroutineContext().ensureActive()
            database.deleteAll(storeName, chunk)
            yield()
        }
    }

    private suspend fun runIncrementalVacuum(): Boolean {
        val activeDriver = driver ?: return false
        return withContext(Dispatchers.IO) {
            var ok = false
            try {
                activeDriver.executeQuery(null, "PRAGMA incremental_vacuum($VACUUM_PAGES_PER_PASS)", { cursor ->
                    cursor.next().value
                    QueryResult.Value(Unit)
                }, 0).value
                ok = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Ignore if driver closed or unsupported.
            }
            try {
                activeDriver.executeQuery(null, "PRAGMA wal_checkpoint(PASSIVE)", { cursor ->
                    cursor.next().value
                    QueryResult.Value(Unit)
                }, 0).value
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Ignore if driver closed or non-WAL mode.
            }
            ok
        }
    }

    private suspend fun batchGetMessages(ids: Collection<String>): Map<String, Message> {
        if (ids.isEmpty()) return emptyMap()
        return batchGetByKeys(messages.storeName, ids, Message.serializer()) { get(it) }
    }

    private suspend fun batchGetReceipts(agent: String, messageIds: Collection<String>): Map<String, MessageReceipt> {
        if (messageIds.isEmpty()) return emptyMap()
        val keyToId = HashMap<String, String>(messageIds.size)
        for (id in messageIds) keyToId[key(agent, id)] = id
        val byKey = batchGetByKeys(receipts.storeName, keyToId.keys, MessageReceipt.serializer()) {
            receipts.read<MessageReceipt>(it)?.value
        }
        val byId = HashMap<String, MessageReceipt>(byKey.size)
        for ((receiptKey, receipt) in byKey) {
            val id = keyToId[receiptKey] ?: receipt.message
            byId[id] = receipt
        }
        return byId
    }

    private suspend fun <T : Any> batchGetByKeys(
        storeName: String,
        keys: Collection<String>,
        serializer: KSerializer<T>,
        fallbackSingle: suspend (String) -> T?,
    ): Map<String, T> {
        if (keys.isEmpty()) return emptyMap()
        val activeDriver = driver
        val activeTable = safeTableName
        val textSerializer = database.objectSerializer as? TextSerializer
        if (activeDriver != null && activeTable != null && textSerializer != null && keys.size > 1) {
            return withContext(Dispatchers.IO) {
                val out = HashMap<String, T>(keys.size)
                for (chunk in keys.chunked(SQL_IN_BATCH)) {
                    val placeholders = chunk.joinToString(",") { "?" }
                    val sql = "SELECT key, value FROM $activeTable WHERE store_name = ? AND key IN ($placeholders)"
                    activeDriver.executeQuery(
                        identifier = null,
                        sql = sql,
                        mapper = { cursor ->
                            while (cursor.next().value) {
                                val k = cursor.getString(0) ?: continue
                                val raw = cursor.getString(1) ?: continue
                                runCatching { textSerializer.deserialize(serializer, raw) }.getOrNull()?.let { out[k] = it }
                            }
                            QueryResult.Value(Unit)
                        },
                        parameters = chunk.size + 1,
                        binders = {
                            bindString(0, storeName)
                            chunk.forEachIndexed { idx, k -> bindString(idx + 1, k) }
                        },
                    ).value
                }
                out
            }
        }
        val out = HashMap<String, T>(keys.size)
        for (k in keys) {
            fallbackSingle(k)?.let { out[k] = it }
        }
        return out
    }

    private fun computeRootId(
        id: String,
        replyParent: Map<String, String?>,
        rootById: MutableMap<String, String>,
    ): String {
        rootById[id]?.let { return it }
        val chain = ArrayList<String>()
        val visited = HashSet<String>()
        var current = id
        while (visited.add(current)) {
            rootById[current]?.let { known ->
                for (item in chain) rootById[item] = known
                return known
            }
            chain.add(current)
            val parentId = replyParent[current] ?: break
            if (parentId !in replyParent) break
            current = parentId
        }
        for (item in chain) rootById[item] = current
        return current
    }

    private suspend fun resolveThreadRoot(message: Message): String {
        threadRoots.read<String>(message.id)?.value?.let { return it }
        val directReply = message.request.replyTo ?: return message.id
        threadRoots.read<String>(directReply)?.value?.let { return it }
        var current = message
        val visited = HashSet<String>()
        while (visited.add(current.id)) {
            val parentId = current.request.replyTo ?: break
            threadRoots.read<String>(parentId)?.value?.let { return it }
            current = get(parentId) ?: break
        }
        return current.id
    }

    private suspend fun indexThread(value: Message) {
        val rootId = resolveThreadRoot(value)
        withContext(NonCancellable) {
            threadRoots.write(value.id, rootId)
            threadIndex.write(threadKey(rootId, value.sentAt, value.id), value.id)
        }
    }

    private suspend fun updateMailboxIndexes(before: MessageReceipt?, after: MessageReceipt) {
        val message = get(after.message) ?: return
        val idxKey = mailboxKey(after.agent, message.sentAt, message.id)
        withContext(NonCancellable) {
            if (before == null) {
                mailboxIndex.write(idxKey, message.id)
            }
            if (after.readAt == null) {
                if (before == null || before.readAt != null) {
                    unreadIndex.write(idxKey, message.id)
                }
            } else if (before == null || before.readAt == null) {
                unreadIndex.delete(idxKey)
            }
        }
    }

    private fun mailboxKey(agent: String, sentAt: Long, id: String): String =
        "${digest(agent)}/${sortableMillis(sentAt)}/$id"

    private fun threadKey(rootId: String, sentAt: Long, id: String): String =
        "$rootId/${sortableMillis(sentAt)}/$id"

    private fun sortableMillis(millis: Long): String =
        (millis xor Long.MIN_VALUE).toULong().toString().padStart(20, '0')

    private fun isRetryable(receipt: MessageReceipt): Boolean =
        receipt.deliveredAt == null && receipt.readAt == null && receipt.attempts < MAX_DELIVERY_ATTEMPTS

    private suspend fun ensureUndelivered(): MutableMap<String, MutableMap<String, MessageReceipt>> {
        undeliveredMailboxes?.let { return it }
        val pending = HashMap<String, MutableMap<String, MessageReceipt>>()
        val rows = if (database.objectSerializer is TextSerializer) {
            receipts.getContaining<MessageReceipt>("\"deliveredAt\":null")
        } else {
            receipts.getAll<MessageReceipt>()
        }
        rows.forEach { entry ->
            val receipt = entry.value
            if (isRetryable(receipt)) {
                pending.getOrPut(receipt.agent) { HashMap() }[receipt.message] = receipt
            }
        }
        undeliveredMailboxes = pending
        return pending
    }

    private suspend fun remember(written: MessageReceipt?) = mailboxGate.withLock {
        if (written == null) {
            undeliveredMailboxes = null
        } else {
            undeliveredMailboxes?.let { pending ->
                if (isRetryable(written)) {
                    pending.getOrPut(written.agent) { HashMap() }[written.message] = written
                } else {
                    val agentPending = pending[written.agent]
                    if (agentPending != null) {
                        agentPending.remove(written.message)
                        if (agentPending.isEmpty()) pending.remove(written.agent)
                    }
                }
            }
        }
    }

    companion object {
        const val MAX_DELIVERY_ATTEMPTS = 10
        const val PREEMPT_RETENTION_MILLIS = 7L * 24L * 60L * 60L * 1000L
        const val DEAD_RECEIPT_RETENTION_MILLIS = 14L * 24L * 60L * 60L * 1000L
        const val READ_RECEIPT_RETENTION_MILLIS = 14L * 24L * 60L * 60L * 1000L
        const val MESSAGE_RETENTION_MILLIS = 30L * 24L * 60L * 60L * 1000L
        const val CHANGE_JOURNAL_RETENTION_MILLIS = 24L * 60L * 60L * 1000L

        private const val RECONCILED_AT_KEY = "reconciledAt"
        private const val RECONCILE_SKEW_MILLIS = 60_000L
        private const val INDEX_VERSION_KEY = "indexVersion"
        private const val CURRENT_INDEX_VERSION = 1
        private const val MIN_INDEX_BATCH = 32
        private const val INDEX_BATCH_SIZE = 500
        private const val INDEX_BATCH_YIELD_MILLIS = 5L
        private const val SQL_IN_BATCH = 200
        private const val PRUNE_BATCH_LIMIT = 2_000
        private const val VACUUM_PAGES_PER_PASS = 512
        private const val KEY_AFTER_SUFFIX = "!"
        private const val INITIAL_RECONCILE_LOOKBACK_MILLIS = 7L * 24L * 60L * 60L * 1000L
    }

    internal fun state(agent: String): ActorStateStore<MailboxCommand, MailboxState> = object : ActorStateStore<MailboxCommand, MailboxState> {
        private val gate = Mutex()
        override suspend fun <Out> transact(input: MailboxCommand, execute: suspend (MailboxState) -> Out): Out {
            return gate.withLock {
                val id = input.id
                val receiptKey = key(agent, id)
                var versionedLookupSupported = true
                val beforeVersioned = try {
                    database.getVersioned(receipts.storeName, receiptKey, MessageReceipt::class, MessageReceipt.serializer())
                } catch (_: UnsupportedOperationException) {
                    versionedLookupSupported = false
                    null
                }
                val before = if (versionedLookupSupported) beforeVersioned?.value else receipt(MessageRef(agent, id))
                val state = MailboxState(before)
                val result = execute(state)
                val after = state.receipt
                if (after != null && after != before) {
                    val textSerializer = database.objectSerializer as? TextSerializer
                    var indexesWrittenInBatch = false
                    val written = if (before == null && versionedLookupSupported && textSerializer != null) {
                        val message = get(after.message)
                        if (message != null) {
                            val idxKey = mailboxKey(after.agent, message.sentAt, message.id)
                            val encodedMessageId = textSerializer.serialize(String.serializer(), message.id)
                            val writes = ArrayList<VersionedWrite>(3)
                            writes.add(
                                VersionedWrite(
                                    storeName = receipts.storeName,
                                    key = receiptKey,
                                    payload = textSerializer.serialize(MessageReceipt.serializer(), after),
                                    expectedVersion = null,
                                ),
                            )
                            writes.add(VersionedWrite(mailboxIndex.storeName, idxKey, encodedMessageId, expectedVersion = null))
                            if (after.readAt == null) {
                                writes.add(VersionedWrite(unreadIndex.storeName, idxKey, encodedMessageId, expectedVersion = null))
                            }
                            val committed = try {
                                database.commit(WriteBatch(writes))
                            } catch (_: UnsupportedOperationException) {
                                false
                            }
                            if (committed) {
                                indexesWrittenInBatch = true
                                true
                            } else {
                                database.compareAndSet(receipts.storeName, receiptKey, null, after, MessageReceipt.serializer())
                            }
                        } else {
                            database.compareAndSet(receipts.storeName, receiptKey, null, after, MessageReceipt.serializer())
                        }
                    } else if (beforeVersioned != null) {
                        database.replace(receipts.storeName, receiptKey, beforeVersioned.version, after, MessageReceipt.serializer())
                    } else {
                        database.compareAndSet(receipts.storeName, receiptKey, before, after, MessageReceipt.serializer())
                    }
                    remember(after.takeIf { written })
                    check(written) { "Mailbox changed in another host; retry the message receipt" }
                    if (!indexesWrittenInBatch && (before == null || (before.readAt == null) != (after.readAt == null))) {
                        updateMailboxIndexes(before, after)
                    }
                }
                result
            }
        }
    }
}

internal class MailboxState(var receipt: MessageReceipt?)
