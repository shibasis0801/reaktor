package dev.shibasis.reaktor.io

import dev.shibasis.reaktor.io.adapters.SharePayload
import dev.shibasis.reaktor.io.adapters.WebShareAdapter
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebShareAdapterFallbackTest {
    @Test
    fun shareTextUsesNativeWebShareWhenAvailableAndHonorsCancel() = runTest {
        val state = js(
            """
            (function () {
                var s = { shared: [], copied: [] };
                s.scope = {
                    navigator: {
                        share: function (data) {
                            s.shared.push(data);
                            return Promise.resolve();
                        },
                        clipboard: {
                            writeText: function (text) {
                                s.copied.push(text);
                                return Promise.resolve();
                            }
                        }
                    }
                };
                return s;
            })()
            """,
        )
        val adapter = WebShareAdapter(state.scope)
        assertTrue(adapter.shareText("hello world", title = "Greeting"))
        assertEquals(1, state.shared.length)
        assertEquals("hello world", state.shared[0].text)
        assertEquals("Greeting", state.shared[0].title)
        assertEquals(0, state.copied.length)

        val cancelled = js(
            """
            (function () {
                var s = { copied: 0 };
                s.scope = {
                    navigator: {
                        share: function () {
                            var err = new Error('cancel');
                            err.name = 'AbortError';
                            return Promise.reject(err);
                        },
                        clipboard: {
                            writeText: function () {
                                s.copied++;
                                return Promise.resolve();
                            }
                        }
                    }
                };
                return s;
            })()
            """,
        )
        assertFalse(WebShareAdapter(cancelled.scope).shareText("hello world", title = "Greeting"))
        assertEquals(0, cancelled.copied)
    }

    @Test
    fun shareTextFallsBackToClipboardWhenWebShareIsAbsentOrFails() = runTest {
        val noShare = js(
            """
            (function () {
                var s = { copied: [] };
                s.scope = {
                    navigator: {
                        clipboard: {
                            writeText: function (text) {
                                s.copied.push(text);
                                return Promise.resolve();
                            }
                        }
                    }
                };
                return s;
            })()
            """,
        )
        assertTrue(WebShareAdapter(noShare.scope).shareText("https://example.invalid/i/code", title = "Invite"))
        assertEquals(1, noShare.copied.length)
        assertEquals("https://example.invalid/i/code", noShare.copied[0])

        val failingShare = js(
            """
            (function () {
                var s = { copied: [] };
                s.scope = {
                    navigator: {
                        share: function () {
                            var err = new Error('unsupported');
                            err.name = 'TypeError';
                            return Promise.reject(err);
                        },
                        clipboard: {
                            writeText: function (text) {
                                s.copied.push(text);
                                return Promise.resolve();
                            }
                        }
                    }
                };
                return s;
            })()
            """,
        )
        assertTrue(WebShareAdapter(failingShare.scope).shareText("fallback copy", title = "Share"))
        assertEquals(1, failingShare.copied.length)
        assertEquals("fallback copy", failingShare.copied[0])
    }

    @Test
    fun missingNavigatorAndDomDegradeGracefullyWithoutThrowing() = runTest {
        val empty = WebShareAdapter(js("({})"))
        val payload = SharePayload("../secret/note.txt", byteArrayOf(1, 2, 3), "text/plain")
        assertFalse(empty.shareText("plain text", title = "Note"))
        assertFalse(empty.shareFile(payload))
        assertFalse(empty.openFile(payload))
        assertFalse(empty.saveFile(payload))
    }

    @Test
    fun cancellingPendingFileOfferRevokesObjectUrlImmediately() = runTest {
        if (js("typeof globalThis.document !== 'undefined'").unsafeCast<Boolean>()) return@runTest
        val state = js(
            """
            (function () {
                var s = { revoked: [] };
                var origDoc = globalThis.document;
                var origWin = globalThis.window;
                var origHtmlEl = globalThis.HTMLElement;
                var origHtmlBtn = globalThis.HTMLButtonElement;
                function FakeElement(tag) {
                    this.tag = tag;
                    this.tabIndex = 0;
                    this.textContent = '';
                    this.type = '';
                    this.style = { cssText: '' };
                    this.children = [];
                }
                FakeElement.prototype.setAttribute = function () {};
                FakeElement.prototype.addEventListener = function () {};
                FakeElement.prototype.removeEventListener = function () {};
                FakeElement.prototype.appendChild = function (child) { this.children.push(child); return child; };
                FakeElement.prototype.querySelector = function () { return null; };
                FakeElement.prototype.focus = function () {};
                FakeElement.prototype.remove = function () {};
                globalThis.HTMLElement = FakeElement;
                globalThis.HTMLButtonElement = FakeElement;
                var fakeDoc = {
                    body: new FakeElement('body'),
                    activeElement: null,
                    createElement: function (tag) { return new FakeElement(tag); },
                    addEventListener: function () {},
                    removeEventListener: function () {}
                };
                var fakeWin = {
                    matchMedia: function () { return { matches: false }; }
                };
                globalThis.document = fakeDoc;
                globalThis.window = fakeWin;
                s.scope = {
                    document: fakeDoc,
                    Blob: function (parts, opts) { this.parts = parts; this.type = opts ? opts.type : ''; },
                    URL: {
                        createObjectURL: function () { return 'blob:offer/1'; },
                        revokeObjectURL: function (u) { s.revoked.push(u); }
                    }
                };
                s.restore = function () {
                    if (origDoc === undefined) delete globalThis.document; else globalThis.document = origDoc;
                    if (origWin === undefined) delete globalThis.window; else globalThis.window = origWin;
                    if (origHtmlEl === undefined) delete globalThis.HTMLElement; else globalThis.HTMLElement = origHtmlEl;
                    if (origHtmlBtn === undefined) delete globalThis.HTMLButtonElement; else globalThis.HTMLButtonElement = origHtmlBtn;
                };
                return s;
            })()
            """,
        )
        try {
            val adapter = WebShareAdapter(state.scope)
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                adapter.openFile(SharePayload("report.pdf", byteArrayOf(1, 2, 3), "application/pdf"))
            }
            job.cancel()
            job.join()
            assertEquals(1, state.revoked.length)
            assertEquals("blob:offer/1", state.revoked[0])
        } finally {
            state.restore()
        }
    }
}
