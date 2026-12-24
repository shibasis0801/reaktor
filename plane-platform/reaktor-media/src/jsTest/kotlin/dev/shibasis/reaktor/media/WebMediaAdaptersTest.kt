package dev.shibasis.reaktor.media

import dev.shibasis.reaktor.media.audio.Playback
import dev.shibasis.reaktor.media.audio.RecordStart
import dev.shibasis.reaktor.media.audio.WebAudioPlayer
import dev.shibasis.reaktor.media.audio.WebAudioRecorder
import dev.shibasis.reaktor.media.camera.CameraAdapter
import dev.shibasis.reaktor.media.camera.CameraFacing
import dev.shibasis.reaktor.media.camera.WebCameraAdapter
import dev.shibasis.reaktor.media.files.JsFilePickerAdapter
import dev.shibasis.reaktor.media.gallery.JsGalleryAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebMediaAdaptersTest {
    @Test
    fun audioRecorderChecksSupportMimePreferencePermissionsAndLifecycle() = runTest {
        assertFalse(WebAudioRecorder.isSupported(js("({ isSecureContext: false })")))
        assertFalse(WebAudioRecorder.isSupported(js("({ isSecureContext: true, navigator: {} })")))

        val recorderState = js(
            """
            (function () {
                var s = { stoppedTracks: 0, closedCtx: 0, clearedIntervals: 0, intervals: [] };
                function FakeMediaRecorder(stream, options) {
                    this.stream = stream;
                    this.mimeType = (options && options.mimeType) || 'audio/webm;codecs=opus';
                    this.state = 'inactive';
                    this.ondataavailable = null;
                    this.onstop = null;
                    this.onerror = null;
                }
                FakeMediaRecorder.isTypeSupported = function (mime) {
                    return mime === 'audio/mp4;codecs=mp4a.40.2' || mime === 'audio/webm;codecs=opus';
                };
                FakeMediaRecorder.prototype.start = function () {
                    this.state = 'recording';
                    if (this.ondataavailable) {
                        this.ondataavailable({ data: new FakeBlob([new Uint8Array([1, 2, 3, 4])], { type: this.mimeType }) });
                    }
                };
                FakeMediaRecorder.prototype.stop = function () {
                    this.state = 'inactive';
                    if (this.ondataavailable) {
                        this.ondataavailable({ data: new FakeBlob([new Uint8Array([5, 6])], { type: this.mimeType }) });
                    }
                    if (this.onstop) this.onstop();
                };
                function FakeBlob(parts, opts) {
                    var arrays = parts.map(function (part) {
                        return part && part._bytes ? part._bytes : part;
                    });
                    var total = 0;
                    for (var i = 0; i < arrays.length; i++) total += arrays[i].length;
                    var merged = new Uint8Array(total);
                    var offset = 0;
                    for (var j = 0; j < arrays.length; j++) {
                        merged.set(arrays[j], offset);
                        offset += arrays[j].length;
                    }
                    this._bytes = merged;
                    this.type = opts ? opts.type : '';
                    this.size = merged.length;
                }
                FakeBlob.prototype.arrayBuffer = function () {
                    return Promise.resolve(this._bytes.buffer);
                };
                function FakeAudioContext() {}
                FakeAudioContext.prototype.createMediaStreamSource = function () {
                    return { connect: function () {} };
                };
                FakeAudioContext.prototype.createAnalyser = function () {
                    return {
                        fftSize: 256,
                        getByteTimeDomainData: function (buf) {
                            for (var i = 0; i < buf.length; i++) buf[i] = i % 2 === 0 ? 192 : 64;
                        }
                    };
                };
                FakeAudioContext.prototype.close = function () { s.closedCtx++; };
                s.scope = {
                    isSecureContext: true,
                    MediaRecorder: FakeMediaRecorder,
                    Blob: FakeBlob,
                    AudioContext: FakeAudioContext,
                    setInterval: function (fn) {
                        s.intervals.push(fn);
                        return s.intervals.length;
                    },
                    clearInterval: function () { s.clearedIntervals++; },
                    navigator: {
                        mediaDevices: {
                            getUserMedia: function () {
                                return Promise.resolve({
                                    getTracks: function () {
                                        return [{ stop: function () { s.stoppedTracks++; } }];
                                    }
                                });
                            }
                        }
                    }
                };
                return s;
            })()
            """,
        )
        assertTrue(WebAudioRecorder.isSupported(recorderState.scope))
        assertEquals("audio/mp4;codecs=mp4a.40.2", WebAudioRecorder.preferredMimeType(recorderState.scope))

        val recorder = WebAudioRecorder(recorderState.scope)
        assertEquals(RecordStart.Success, recorder.start())
        assertTrue(recorder.recording.value)
        recorderState.intervals[0]()
        assertTrue(recorder.level.value > 0f)

        val recorded = recorder.stop()
        assertNotNull(recorded)
        assertEquals("audio/mp4", recorded.mimeType)
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 6), recorded.bytes)
        assertFalse(recorder.recording.value)
        assertEquals(0f, recorder.level.value)
        assertEquals(1, recorderState.stoppedTracks)
        assertEquals(1, recorderState.closedCtx)
        assertEquals(1, recorderState.clearedIntervals)

        val deniedScope = js(
            """
            ({
                isSecureContext: true,
                MediaRecorder: function () {},
                navigator: {
                    mediaDevices: {
                        getUserMedia: function () {
                            var err = new Error('blocked');
                            err.name = 'NotAllowedError';
                            return Promise.reject(err);
                        }
                    }
                }
            })
            """,
        )
        assertEquals(RecordStart.PermissionFailure, WebAudioRecorder(deniedScope).start())
    }

    @Test
    fun cameraAdapterHandlesPermissionsFacingFallbackSwitchCaptureAndStop() = runTest {
        assertFalse(WebCameraAdapter.isSupported(js("({ isSecureContext: false })")))

        val state = js(
            """
            (function () {
                var s = { calls: [], stopped: 0 };
                s.scope = {
                    isSecureContext: true,
                    navigator: {
                        mediaDevices: {
                            getUserMedia: function (constraints) {
                                s.calls.push(constraints);
                                if (constraints.video && constraints.video.facingMode && constraints.video.facingMode.ideal === 'environment' && s.calls.length === 1) {
                                    var err = new Error('overconstrained');
                                    err.name = 'OverconstrainedError';
                                    return Promise.reject(err);
                                }
                                return Promise.resolve({
                                    id: 'stream-' + s.calls.length,
                                    getTracks: function () {
                                        return [{ stop: function () { s.stopped++; } }];
                                    }
                                });
                            }
                        }
                    },
                    document: {
                        createElement: function (tag) {
                            if (tag === 'canvas') {
                                return {
                                    width: 0,
                                    height: 0,
                                    getContext: function () {
                                        return { drawImage: function () {} };
                                    },
                                    toBlob: function (cb) {
                                        var bytes = new Uint8Array([0xFF, 0xD8, 0xFF, 0xD9]);
                                        cb({
                                            arrayBuffer: function () { return Promise.resolve(bytes.buffer); }
                                        });
                                    }
                                };
                            }
                            return {};
                        }
                    }
                };
                return s;
            })()
            """,
        )
        assertTrue(WebCameraAdapter.isSupported(state.scope))
        val camera = WebCameraAdapter(state.scope)
        val preview = js("({ videoWidth: 1600, videoHeight: 1200, style: {}, srcObject: null, play: function () { return Promise.resolve(); }, pause: function () {} })")
        camera.attachPreviewForTest(preview)

        assertEquals(CameraAdapter.CameraStart.Success, camera.start(CameraFacing.Back))
        assertEquals(2, state.calls.length)
        assertEquals(CameraFacing.Back, camera.facing.value)
        assertNotNull(preview.srcObject)

        val shot = camera.capturePhoto()
        assertNotNull(shot)
        assertEquals("image/jpeg", shot.mimeType)
        assertEquals(1600, shot.width)
        assertEquals(1200, shot.height)
        assertEquals(4, shot.bytes.size)

        assertEquals(CameraAdapter.CameraStart.Success, camera.switchCamera())
        assertEquals(CameraFacing.Front, camera.facing.value)
        assertEquals("scaleX(-1)", preview.style.transform)
        assertEquals(1, state.stopped)

        camera.stop()
        assertEquals(2, state.stopped)
        assertNull(preview.srcObject)
        assertNull(camera.capturePhoto())

        val denied = js(
            """
            ({
                isSecureContext: true,
                navigator: {
                    mediaDevices: {
                        getUserMedia: function () {
                            var err = new Error('denied');
                            err.name = 'NotAllowedError';
                            return Promise.reject(err);
                        }
                    }
                }
            })
            """,
        )
        assertEquals(CameraAdapter.CameraStart.PermissionFailure, WebCameraAdapter(denied).start())
    }

    @Test
    fun galleryAndFilePickerEnforceReadLimitMultiPickAndFocusCancelFallback() = runTest {
        assertNull(JsGalleryAdapter(js("({})")).pickImage())
        assertNull(JsFilePickerAdapter(js("({})")).pick(listOf("application/pdf")))

        val pickerScope = js(
            """
            (function () {
                var s = { mode: 'overLimit', focusHandlers: [], lastInput: null };
                function makeFile(name, type, byteArray, fakeSize) {
                    var bytes = new Uint8Array(byteArray);
                    return {
                        name: name,
                        type: type,
                        size: fakeSize !== undefined ? fakeSize : bytes.length,
                        arrayBuffer: function () { return Promise.resolve(bytes.buffer); }
                    };
                }
                s.scope = {
                    setTimeout: function (fn) { fn(); return 1; },
                    clearTimeout: function () {},
                    addEventListener: function (event, fn) {
                        if (event === 'focus') s.focusHandlers.push(fn);
                    },
                    removeEventListener: function (event, fn) {
                        if (event === 'focus') {
                            s.focusHandlers = s.focusHandlers.filter(function (item) { return item !== fn; });
                        }
                    },
                    document: {
                        body: { appendChild: function (el) { return el; } },
                        createElement: function () {
                            var input = {
                                type: '',
                                accept: '',
                                multiple: false,
                                style: { display: '' },
                                files: null
                            };
                            input.onchange = null;
                                if (s.mode !== 'focusCancel') input.oncancel = null;
                                input.remove = function () {};
                                input.click = function () {
                                    if (s.mode === 'overLimit') {
                                        input.files = [makeFile('huge.pdf', 'application/pdf', [1, 2], 5000)];
                                        if (input.onchange) input.onchange();
                                    } else if (s.mode === 'multi') {
                                        input.files = [
                                            makeFile('a.png', 'image/png', [1, 2, 3]),
                                            makeFile('b.png', 'image/png', [4, 5, 6, 7]),
                                            makeFile('c.png', 'image/png', [8, 9])
                                        ];
                                        if (input.onchange) input.onchange();
                                    } else if (s.mode === 'nativeCancel') {
                                        input.files = [];
                                        if (input.oncancel) input.oncancel();
                                    } else if (s.mode === 'focusCancel') {
                                        input.files = [];
                                        s.focusHandlers.slice().forEach(function (fn) { fn(); });
                                    }
                                };
                            s.lastInput = input;
                            return input;
                        }
                    }
                };
                return s;
            })()
            """,
        )
        val filePicker = JsFilePickerAdapter(pickerScope.scope).apply { readLimit = 1024L }
        val tooLarge = filePicker.pick(listOf("application/pdf"))
        assertNotNull(tooLarge)
        assertEquals(0, tooLarge.bytes.size)
        assertEquals(5000L, tooLarge.size)
        assertEquals("application/pdf", tooLarge.mimeType)

        pickerScope.mode = "multi"
        val gallery = JsGalleryAdapter(pickerScope.scope)
        val picked = gallery.pickImages(limit = 2)
        assertTrue(pickerScope.lastInput.multiple as Boolean)
        assertEquals(2, picked.size)
        assertEquals("a.png", picked[0].suggestedName)
        assertEquals("b.png", picked[1].suggestedName)

        pickerScope.mode = "nativeCancel"
        assertNull(gallery.pickImage())
        assertEquals(0, pickerScope.focusHandlers.length)

        pickerScope.mode = "focusCancel"
        assertNull(gallery.pickImage())
        assertEquals(0, pickerScope.focusHandlers.length)
    }

    @Test
    fun audioPlayerStopsCleanlyOnMediaErrorAndClampsSpeed() = runTest {
        val state = js(
            """
            (function () {
                var s = { revoked: [], cleared: 0, audio: null };
                function FakeAudio() {
                    this.preload = '';
                    this.src = '';
                    this.currentTime = 0;
                    this.duration = 12;
                    this.paused = false;
                    this.playbackRate = 1;
                    this.defaultPlaybackRate = 1;
                    this.onended = null;
                    this.onerror = null;
                    s.audio = this;
                }
                FakeAudio.prototype.play = function () { return Promise.resolve(); };
                FakeAudio.prototype.pause = function () { this.paused = true; };
                FakeAudio.prototype.removeAttribute = function () { this.src = ''; };
                FakeAudio.prototype.load = function () {};
                s.scope = {
                    Audio: FakeAudio,
                    Blob: function (parts, opts) { this.parts = parts; this.type = opts ? opts.type : ''; },
                    URL: {
                        createObjectURL: function () { return 'blob:audio/1'; },
                        revokeObjectURL: function (u) { s.revoked.push(u); }
                    },
                    setInterval: function () { return 42; },
                    clearInterval: function () { s.cleared++; }
                };
                return s;
            })()
            """,
        )
        val player = WebAudioPlayer(state.scope)
        player.setSpeed(1.5f)
        player.play("voice-1", byteArrayOf(0, 0, 0, 0, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 0))
        val active = player.playback.value as? Playback.Active
        assertNotNull(active)
        assertEquals("voice-1", active.key)
        assertEquals(1.5f, state.audio.playbackRate)

        state.audio.onerror()
        assertEquals(Playback.Idle, player.playback.value)
        assertEquals(1, state.revoked.length)
        assertEquals(1, state.cleared)
    }

    @Test
    fun pendingGetUserMediaCancellationStopsOrphanedCameraAndMicTracks() = runTest {
        val camState = js(
            """
            (function () {
                var s = { stopped: 0, resolveStream: null };
                s.scope = {
                    isSecureContext: true,
                    navigator: {
                        mediaDevices: {
                            getUserMedia: function () {
                                return new Promise(function (resolve) {
                                    s.resolveStream = function () {
                                        resolve({
                                            getTracks: function () {
                                                return [{ stop: function () { s.stopped++; } }];
                                            }
                                        });
                                    };
                                });
                            }
                        }
                    }
                };
                return s;
            })()
            """,
        )
        val camera = WebCameraAdapter(camState.scope)
        var cameraCancelled = false
        val camJob = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                camera.start(CameraFacing.Back)
            } catch (cancelled: CancellationException) {
                cameraCancelled = true
                throw cancelled
            }
        }
        camJob.cancel()
        camJob.join()
        assertTrue(cameraCancelled)
        camState.resolveStream()
        js("Promise.resolve()").unsafeCast<Promise<Any?>>().await()
        assertEquals(1, camState.stopped)

        val micState = js(
            """
            (function () {
                var s = { stopped: 0, resolveStream: null, closedCtx: 0, triggerStop: null };
                function ThrowingAudioContext() {}
                ThrowingAudioContext.prototype.createMediaStreamSource = function () {
                    throw new Error('metering unsupported');
                };
                ThrowingAudioContext.prototype.close = function () { s.closedCtx++; };
                function AsyncStopMediaRecorder() {
                    this.mimeType = 'audio/mp4';
                    this.state = 'inactive';
                    this.ondataavailable = null;
                    this.onstop = null;
                    this.onerror = null;
                }
                AsyncStopMediaRecorder.isTypeSupported = function (m) { return m === 'audio/mp4'; };
                AsyncStopMediaRecorder.prototype.start = function () {
                    this.state = 'recording';
                    if (this.ondataavailable) this.ondataavailable({ data: new Uint8Array([9, 8]) });
                };
                AsyncStopMediaRecorder.prototype.stop = function () {
                    var self = this;
                    self.state = 'inactive';
                    s.triggerStop = function () { if (self.onstop) self.onstop(); };
                };
                s.pendingScope = {
                    isSecureContext: true,
                    MediaRecorder: AsyncStopMediaRecorder,
                    navigator: {
                        mediaDevices: {
                            getUserMedia: function () {
                                return new Promise(function (resolve) {
                                    s.resolveStream = function () {
                                        resolve({
                                            getTracks: function () {
                                                return [{ stop: function () { s.stopped++; } }];
                                            }
                                        });
                                    };
                                });
                            }
                        }
                    }
                };
                s.raceScope = {
                    isSecureContext: true,
                    MediaRecorder: AsyncStopMediaRecorder,
                    AudioContext: ThrowingAudioContext,
                    navigator: {
                        mediaDevices: {
                            getUserMedia: function () {
                                return Promise.resolve({
                                    getTracks: function () {
                                        return [{ stop: function () { s.stopped++; } }];
                                    }
                                });
                            }
                        }
                    }
                };
                return s;
            })()
            """,
        )
        val pendingRecorder = WebAudioRecorder(micState.pendingScope)
        var micCancelled = false
        val micJob = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                pendingRecorder.start()
            } catch (cancelled: CancellationException) {
                micCancelled = true
                throw cancelled
            }
        }
        micJob.cancel()
        micJob.join()
        assertTrue(micCancelled)
        micState.resolveStream()
        js("Promise.resolve()").unsafeCast<Promise<Any?>>().await()
        assertEquals(1, micState.stopped)

        val raceRecorder = WebAudioRecorder(micState.raceScope)
        assertEquals(RecordStart.Success, raceRecorder.start())
        assertEquals(1, micState.closedCtx)
        var stopResult: dev.shibasis.reaktor.media.audio.RecordedAudio? = dev.shibasis.reaktor.media.audio.RecordedAudio(byteArrayOf(1), "audio/mp4", 1)
        val stopJob = launch(start = CoroutineStart.UNDISPATCHED) {
            stopResult = raceRecorder.stop()
        }
        raceRecorder.cancel()
        micState.triggerStop()
        stopJob.join()
        assertNull(stopResult)
    }

    @Test
    fun cancellingVideoMetadataProbeStillRevokesObjectUrl() = runTest {
        val state = js(
            """
            (function () {
                var s = { created: 0, revoked: [] };
                var file = {
                    name: 'clip.mp4',
                    type: 'video/mp4',
                    size: 4,
                    arrayBuffer: function () { return Promise.resolve(new Uint8Array([1, 2, 3, 4]).buffer); }
                };
                s.file = file;
                s.scope = {
                    URL: {
                        createObjectURL: function () { s.created++; return 'blob:video/99'; },
                        revokeObjectURL: function (u) { s.revoked.push(u); }
                    },
                    document: {
                        createElement: function () {
                            return {
                                preload: '',
                                muted: false,
                                src: '',
                                onloadedmetadata: null,
                                onloadeddata: null,
                                onerror: null,
                                setAttribute: function () {},
                                removeAttribute: function () { this.src = ''; },
                                load: function () {}
                            };
                        }
                    }
                };
                return s;
            })()
            """,
        )
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            readPickedFile(state.file, "video/mp4", scope = state.scope)
        }
        repeat(4) { js("Promise.resolve()").unsafeCast<Promise<Any?>>().await() }
        assertEquals(1, state.created)
        job.cancel()
        job.join()
        assertEquals(1, state.revoked.length)
        assertEquals("blob:video/99", state.revoked[0])
    }
}
