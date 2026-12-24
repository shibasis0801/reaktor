package dev.shibasis.reaktor.cloudflare.runtime

import kotlinx.coroutines.await
import org.khronos.webgl.ArrayBufferView
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array
import kotlin.js.Promise

internal suspend fun readBoundedStream(stream: dynamic, maxBytes: Int): ByteArray {
    require(maxBytes in 1..8_388_608)
    val reader = stream?.getReader() ?: return ByteArray(0)
    val chunks = mutableListOf<Uint8Array>()
    var size = 0
    try {
        while (true) {
            val next = reader.read().unsafeCast<Promise<dynamic>>().await()
            if (next.done == true) break
            val view = next.value.unsafeCast<ArrayBufferView>()
            val length = view.byteLength
            require(length <= maxBytes - size) { "Stream exceeds its preview limit" }
            size += length
            chunks += Uint8Array(view.buffer, view.byteOffset, length)
        }
    } finally {
        try { reader.cancel().unsafeCast<Promise<dynamic>>().await() } finally { reader.releaseLock() }
    }
    val combined = Uint8Array(size)
    var offset = 0
    chunks.forEach { chunk ->
        combined.set(chunk, offset)
        offset += chunk.byteLength
    }
    return Int8Array(combined.buffer, combined.byteOffset, combined.byteLength).unsafeCast<ByteArray>()
}
