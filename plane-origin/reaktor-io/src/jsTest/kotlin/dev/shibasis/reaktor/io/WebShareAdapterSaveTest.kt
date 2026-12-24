package dev.shibasis.reaktor.io

import dev.shibasis.reaktor.io.adapters.BrowserShareAdapter
import dev.shibasis.reaktor.io.adapters.SharePayload
import dev.shibasis.reaktor.io.adapters.WebShareAdapter
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebShareAdapterSaveTest {
    @Test
    fun saveFileReturnsFalseWhenDomIsUnavailable() = runTest {
        if (js("typeof globalThis.document !== 'undefined'").unsafeCast<Boolean>()) return@runTest
        val payload = SharePayload("photo.png", byteArrayOf(1, 2, 3), "image/png")
        assertFalse(WebShareAdapter().saveFile(payload))
        assertFalse(BrowserShareAdapter().saveFile(payload))
    }

    @Test
    fun saveFileTriggersBlobDownloadWithSanitizedNameAndRevokesUrl() = runTest {
        val hadDocument = js("typeof globalThis.document !== 'undefined'").unsafeCast<Boolean>()
        if (hadDocument) return@runTest

        val state: dynamic = js(
            """
            (function () {
                var s = { created: [], clicked: 0, removed: 0, appended: 0, revoked: [], timeouts: [], lastAnchor: null };
                var origURL = globalThis.URL;
                var origSetTimeout = globalThis.setTimeout;
                globalThis.document = {
                    body: {
                        appendChild: function (el) { s.appended++; return el; }
                    },
                    createElement: function (tag) {
                        var anchor = {
                            tag: tag,
                            href: "",
                            rel: "",
                            download: "",
                            style: { display: "" },
                            click: function () { s.clicked++; },
                            remove: function () { s.removed++; }
                        };
                        s.lastAnchor = anchor;
                        return anchor;
                    }
                };
                globalThis.URL = {
                    createObjectURL: function (blob) {
                        s.created.push(blob.type || "");
                        return "blob:test/" + s.created.length;
                    },
                    revokeObjectURL: function (url) {
                        s.revoked.push(url);
                    }
                };
                globalThis.setTimeout = function (fn, ms) {
                    s.timeouts.push({ fn: fn, ms: ms });
                    return s.timeouts.length;
                };
                s.restore = function () {
                    delete globalThis.document;
                    globalThis.URL = origURL;
                    globalThis.setTimeout = origSetTimeout;
                };
                return s;
            })()
            """,
        )
        try {
            val payload = SharePayload("../../vacation/sunset.png", byteArrayOf(10, 20, 30), "image/png")
            assertTrue(WebShareAdapter().saveFile(payload))
            assertEquals(1, state.appended)
            assertEquals(1, state.clicked)
            assertEquals(1, state.removed)
            assertEquals("sunset.png", state.lastAnchor.download)
            assertEquals("blob:test/1", state.lastAnchor.href)
            assertEquals("image/png", state.created[0])

            assertTrue(BrowserShareAdapter().saveFile(SharePayload("clip.mp4", byteArrayOf(4, 5), "video/mp4")))
            assertEquals(2, state.clicked)
            assertEquals("clip.mp4", state.lastAnchor.download)
            assertEquals("video/mp4", state.created[1])

            js("for (var i = 0; i < state.timeouts.length; i++) state.timeouts[i].fn();")
            assertEquals(2, state.revoked.length)
            assertEquals("blob:test/1", state.revoked[0])
            assertEquals("blob:test/2", state.revoked[1])
        } finally {
            state.restore()
        }
    }
}
