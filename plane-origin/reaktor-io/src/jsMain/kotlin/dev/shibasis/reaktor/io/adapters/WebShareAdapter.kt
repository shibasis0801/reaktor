package dev.shibasis.reaktor.io.adapters

import dev.shibasis.reaktor.core.framework.toUint8Array
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.core.web.TapSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.js.Promise

class WebShareAdapter internal constructor(
    private val scope: dynamic,
) : ShareAdapter<Unit>(Unit) {
    constructor() : this(js("globalThis"))

    override suspend fun shareText(text: String, title: String?, subject: String?): Boolean {
        val data = js("({})")
        data.text = text
        if (title != null) data.title = title
        return share(data, heading = title ?: "Share", copyable = text)
    }

    override suspend fun shareFile(payload: SharePayload): Boolean {
        val file = payload.toFile(scope)
        if (file != null) {
            val data = js("({})")
            data.files = arrayOf(file)
            data.title = payload.title ?: payload.fileName
            if (canShare(data)) return share(data, heading = payload.title ?: payload.fileName, copyable = null)
        }
        return offer(payload, action = "Download ${safeFileName(payload.fileName)}", download = true)
    }

    override suspend fun openFile(payload: SharePayload): Boolean =
        offer(payload, action = "Open ${safeFileName(payload.fileName)}", download = false)

    override suspend fun saveFile(payload: SharePayload): Boolean = runCatching {
        val doc: dynamic = documentOrNull()
        val urls: dynamic = urlOrNull()
        if (doc == null || urls == null || urls.createObjectURL == null) return false
        val address = objectUrl(payload) ?: return false
        val anchor: dynamic = doc.createElement("a")
        anchor.href = address
        anchor.rel = "noopener"
        anchor.download = safeFileName(payload.fileName)
        anchor.style.display = "none"
        val parent: dynamic = doc.body ?: doc.documentElement
        if (parent == null) {
            runCatching { revokeObjectUrl(address) }
            return false
        }
        parent.appendChild(anchor)
        anchor.click()
        anchor.remove()
        scheduleRevoke(address)
        true
    }.getOrDefault(false)

    private suspend fun share(data: dynamic, heading: String, copyable: String?): Boolean {
        val nav = navigatorOrNull()
        if (nav == null || jsTypeOf(nav.share) != "function") {
            return copyable?.let { fallbackCopy(heading, it) } ?: false
        }
        return when (attempt(nav, data)) {
            Outcome.Shared -> true
            Outcome.Cancelled -> false
            Outcome.NeedsTap -> shareWithTap(nav, data, heading, copyable)
            Outcome.Failed -> copyable?.let { fallbackCopy(heading, it) } ?: false
        }
    }

    private suspend fun attempt(nav: dynamic, data: dynamic): Outcome = try {
        nav.share(data).unsafeCast<Promise<Any?>>().await()
        Outcome.Shared
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        outcomeOf(error)
    }

    private suspend fun fallbackCopy(heading: String, text: String): Boolean {
        if (writeClipboard(text)) return true
        if (documentOrNull() == null) return false
        return copyWithTap(heading, text)
    }

    private suspend fun shareWithTap(nav: dynamic, data: dynamic, heading: String, copyable: String?): Boolean {
        if (documentOrNull() == null) return copyable?.let { writeClipboard(it) } ?: false
        return suspendCancellableCoroutine { continuation ->
            val sheet = TapSheet.open(heading, message = copyable) {
                if (continuation.isActive) continuation.resume(false)
            }
            sheet.button("Share") {
                sheet.close()
                try {
                    nav.share(data).unsafeCast<Promise<Any?>>().then<Unit>(
                        onFulfilled = { if (continuation.isActive) continuation.resume(true) },
                        onRejected = { error -> if (continuation.isActive) continuation.resume(outcomeOf(error) == Outcome.Shared) },
                    )
                } catch (_: Throwable) {
                    if (continuation.isActive) continuation.resume(false)
                }
            }
            if (copyable != null) sheet.button("Copy", primary = false) {
                sheet.close()
                copyInsideGesture(copyable) { copied ->
                    if (continuation.isActive) continuation.resume(copied)
                }
            }
            continuation.invokeOnCancellation { sheet.close() }
        }
    }

    private suspend fun copyWithTap(heading: String, text: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            val sheet = TapSheet.open(heading, message = text) {
                if (continuation.isActive) continuation.resume(false)
            }
            sheet.button("Copy") {
                sheet.close()
                copyInsideGesture(text) { copied ->
                    if (continuation.isActive) continuation.resume(copied)
                }
            }
            continuation.invokeOnCancellation { sheet.close() }
        }

    private suspend fun offer(payload: SharePayload, action: String, download: Boolean): Boolean {
        val doc = documentOrNull() ?: return false
        val address = objectUrl(payload) ?: return false
        return suspendCancellableCoroutine { continuation ->
            var revoked = false
            fun revokeNow() {
                if (!revoked) {
                    revoked = true
                    revokeObjectUrl(address)
                }
            }
            fun revokeLater() {
                if (!revoked) {
                    revoked = true
                    scheduleRevoke(address)
                }
            }
            val sheet = TapSheet.open(payload.title ?: safeFileName(payload.fileName)) {
                revokeLater()
                if (continuation.isActive) continuation.resume(false)
            }
            sheet.button(action) {
                sheet.close()
                val anchor: dynamic = doc.createElement("a")
                anchor.href = address
                anchor.rel = "noopener"
                if (download) anchor.download = safeFileName(payload.fileName) else anchor.target = "_blank"
                (doc.body ?: doc.documentElement)?.appendChild(anchor)
                anchor.click()
                anchor.remove()
                revokeLater()
                if (continuation.isActive) continuation.resume(true)
            }
            continuation.invokeOnCancellation {
                sheet.close()
                revokeNow()
            }
        }
    }

    private suspend fun writeClipboard(text: String): Boolean {
        val clipboard = navigatorOrNull()?.clipboard
        if (clipboard != null && jsTypeOf(clipboard.writeText) == "function") {
            val wrote = runCatchingCancellable {
                clipboard.writeText(text).unsafeCast<Promise<Any?>>().await()
                true
            }.getOrDefault(false)
            if (wrote) return true
        }
        return execCommandCopy(text)
    }

    private fun copyInsideGesture(text: String, onDone: (Boolean) -> Unit) {
        val clipboard = navigatorOrNull()?.clipboard
        if (clipboard != null && jsTypeOf(clipboard.writeText) == "function") {
            try {
                clipboard.writeText(text).unsafeCast<Promise<Any?>>().then<Unit>(
                    onFulfilled = { onDone(true) },
                    onRejected = { onDone(execCommandCopy(text)) },
                )
                return
            } catch (_: Throwable) {
            }
        }
        onDone(execCommandCopy(text))
    }

    private fun execCommandCopy(text: String): Boolean = runCatching {
        val doc = documentOrNull() ?: return false
        val parent = doc.body ?: doc.documentElement ?: return false
        val area: dynamic = doc.createElement("textarea")
        area.value = text
        area.setAttribute("readonly", "")
        area.style.cssText = "position:fixed;top:0;left:0;opacity:0;pointer-events:none;"
        parent.appendChild(area)
        area.select()
        val copied = runCatching { doc.execCommand("copy") == true }.getOrDefault(false)
        area.remove()
        copied
    }.getOrDefault(false)

    private fun canShare(data: dynamic): Boolean {
        val nav = navigatorOrNull() ?: return false
        if (jsTypeOf(nav.share) != "function" || jsTypeOf(nav.canShare) != "function") return false
        return runCatching { nav.canShare(data) == true }.getOrDefault(false)
    }

    private fun navigatorOrNull(): dynamic = defined(scope.navigator)

    private fun documentOrNull(): dynamic = defined(scope.document)

    private fun urlOrNull(): dynamic = defined(scope.URL)

    private fun defined(value: dynamic): dynamic = if (value != null && value != undefined) value else null

    private fun objectUrl(payload: SharePayload): String? = runCatching {
        val urls = urlOrNull() ?: return null
        if (jsTypeOf(urls.createObjectURL) != "function") return null
        val bytes = payload.bytes.toUint8Array()
        val options = js("({})")
        options.type = payload.mimeType
        val blobCtor = scope.Blob ?: js("Blob")
        val blob = js("(function (Ctor, b, o) { return new Ctor([b], o); })")(blobCtor, bytes, options)
        urls.createObjectURL(blob) as? String
    }.getOrNull()

    private fun revokeObjectUrl(address: String) {
        runCatching { urlOrNull()?.revokeObjectURL(address) }
    }

    private fun scheduleRevoke(address: String) {
        val timer = scope.setTimeout
        if (jsTypeOf(timer) == "function") {
            timer({ revokeObjectUrl(address) }, 60_000)
        } else {
            revokeObjectUrl(address)
        }
    }

    private enum class Outcome { Shared, Cancelled, NeedsTap, Failed }

    private fun outcomeOf(error: dynamic): Outcome = when (error?.name as? String) {
        "AbortError" -> Outcome.Cancelled
        "NotAllowedError" -> Outcome.NeedsTap
        else -> Outcome.Failed
    }
}

private fun SharePayload.toFile(scope: dynamic): dynamic = runCatching {
    val fileCtor = scope.File ?: js("typeof File !== 'undefined' ? File : null") ?: return null
    val bytes = this.bytes.toUint8Array()
    val name = safeFileName(fileName)
    val options = js("({})")
    options.type = mimeType
    js("(function (Ctor, b, n, o) { return new Ctor([b], n, o); })")(fileCtor, bytes, name, options)
}.getOrNull()
