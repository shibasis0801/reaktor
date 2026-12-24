@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.notification.service

import dev.shibasis.reaktor.notification.DarwinSealedNoticePreviews
import dev.shibasis.reaktor.notification.SealedNotice
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSData
import platform.Foundation.NSLock
import platform.Foundation.create
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationContent
import platform.UserNotifications.UNNotificationRequest

class KotlinNotificationService(
    namespace: String? = null,
    appGroup: String? = null,
    keychainGroup: String? = null,
    private val previewBody: ((String, ByteArray) -> String?)? = null,
) {
    private val previews = if (namespace != null && appGroup != null && keychainGroup != null) {
        DarwinSealedNoticePreviews(namespace, appGroup, keychainGroup)
    } else {
        null
    }
    private val lock = NSLock()

    private class PendingDelivery(
        val original: UNNotificationContent,
        var bestAttempt: UNNotificationContent = original,
        var deliver: ((UNNotificationContent) -> Unit)?,
        var job: Job? = null,
    )

    private val pending = mutableListOf<PendingDelivery>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun receive(request: UNNotificationRequest, withContentHandler: (UNNotificationContent) -> Unit) {
        val delivery = PendingDelivery(original = request.content, deliver = withContentHandler)
        lock.lock()
        try {
            pending += delivery
        } finally {
            lock.unlock()
        }
        val job = scope.launch {
            var best = request.content
            try {
                val enriched = decryptPreview(request.content)
                best = enriched
                updateBestAttempt(delivery, enriched)
                NotificationContentKernel.enrich(enriched) { result -> finish(delivery, result) }
            } catch (cancelled: CancellationException) {
                finish(delivery, best)
                throw cancelled
            } catch (_: Throwable) {
                finish(delivery, best)
            }
        }
        attachJob(delivery, job)
    }

    fun expire() {
        lock.lock()
        val active = try {
            pending.map { Triple(it, it.bestAttempt, it.job) }
        } finally {
            lock.unlock()
        }
        active.forEach { (delivery, bestAttempt, job) ->
            job?.cancel()
            finish(delivery, bestAttempt)
        }
    }

    private suspend fun decryptPreview(content: UNNotificationContent): UNNotificationContent {
        val notice = SealedNotice.fromPushData(content.userInfo) ?: return content
        val formatter = previewBody ?: return content
        val body = withTimeoutOrNull(PreviewDecryptTimeoutMillis) {
            previews?.open(notice) { carrier, bytes ->
                formatter(requireNotNull(carrier.encode()), bytes)
            }
        } ?: return content
        return (content.mutableCopy() as? UNMutableNotificationContent)?.apply { setBody(body) } ?: content
    }

    private fun updateBestAttempt(delivery: PendingDelivery, content: UNNotificationContent) {
        lock.lock()
        try {
            delivery.bestAttempt = content
        } finally {
            lock.unlock()
        }
    }

    private fun attachJob(delivery: PendingDelivery, job: Job) {
        lock.lock()
        val active = try {
            if (delivery.deliver != null) {
                delivery.job = job
                true
            } else {
                false
            }
        } finally {
            lock.unlock()
        }
        if (!active) job.cancel()
    }

    private fun finish(delivery: PendingDelivery, content: UNNotificationContent) {
        lock.lock()
        val completion = try {
            pending.remove(delivery)
            delivery.job = null
            delivery.deliver.also { delivery.deliver = null }
        } finally {
            lock.unlock()
        }
        completion?.invoke(content)
    }

    companion object {
        private const val PreviewDecryptTimeoutMillis = 1500L

        @OptIn(BetaInteropApi::class)
        fun copyBytes(bytes: ByteArray): NSData =
            if (bytes.isEmpty()) {
                NSData()
            } else {
                bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
            }
    }
}
