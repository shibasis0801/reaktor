package dev.shibasis.reaktor.web.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One capture at a time. A late callback cannot complete a newer document's request. */
internal class Snapshots {
    private class Request(val id: Long, val result: CompletableDeferred<ByteArray?> = CompletableDeferred())

    private val requests = AtomicLong()
    private val pending = AtomicReference<Request?>()
    private val permit = Semaphore(1)

    suspend fun capture(send: (Long) -> Unit): ByteArray? = permit.withPermit {
        val request = Request(requests.incrementAndGet())
        pending.set(request)
        try {
            send(request.id)
            request.result.await()
        } finally {
            pending.compareAndSet(request, null)
        }
    }

    fun receive(id: Long, png: ByteArray?) {
        pending.get()?.takeIf { it.id == id }?.result?.complete(png)
    }

    fun discard() {
        pending.getAndSet(null)?.result?.complete(null)
    }
}
