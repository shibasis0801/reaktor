package dev.shibasis.reaktor.core.adapters

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WebPermissionAdapterTest {
    @Test
    fun notificationPermissionReflectsUnavailableInsecureAndBrowserStates() = runTest {
        val absent = WebPermissionAdapter(js("({ isSecureContext: true })"))
        val unavailable = absent.getNotificationPermissionStatus()
        assertEquals(PermissionPlatform.Js, unavailable.platform)
        assertEquals(NotificationPermissionState.Unavailable, unavailable.state)
        assertFalse(unavailable.canRequest)
        assertFalse(unavailable.appNotificationsEnabled)

        val insecure = WebPermissionAdapter(
            js("({ isSecureContext: false, Notification: { permission: 'default' } })"),
        )
        assertEquals(NotificationPermissionState.Unavailable, insecure.getNotificationPermissionStatus().state)

        val granted = WebPermissionAdapter(
            js("({ isSecureContext: true, Notification: { permission: 'granted' } })"),
        )
        val grantedStatus = granted.getNotificationPermissionStatus()
        assertEquals(NotificationPermissionState.Granted, grantedStatus.state)
        assertTrue(grantedStatus.appNotificationsEnabled)
        assertFalse(grantedStatus.canRequest)

        val denied = WebPermissionAdapter(
            js("({ isSecureContext: true, Notification: { permission: 'denied' } })"),
        )
        val deniedStatus = denied.getNotificationPermissionStatus()
        assertEquals(NotificationPermissionState.Denied, deniedStatus.state)
        assertFalse(deniedStatus.appNotificationsEnabled)
        assertFalse(deniedStatus.canRequest)
    }

    @Test
    fun notificationRequestSupportsPromiseAndLegacyCallbackForms() = runTest {
        val promiseScope = js(
            """
            ({
                isSecureContext: true,
                Notification: {
                    permission: 'default',
                    requestPermission: function () {
                        this.permission = 'granted';
                        return Promise.resolve('granted');
                    }
                }
            })
            """,
        )
        val promiseAdapter = WebPermissionAdapter(promiseScope)
        assertEquals(NotificationPermissionState.NotDetermined, promiseAdapter.getNotificationPermissionStatus().state)
        val requested = promiseAdapter.requestNotificationPermission()
        assertEquals(NotificationPermissionState.Granted, requested.state)
        assertTrue(requested.appNotificationsEnabled)

        val callbackScope = js(
            """
            ({
                isSecureContext: true,
                Notification: {
                    permission: 'default',
                    requestPermission: function (cb) {
                        this.permission = 'denied';
                        cb('denied');
                    }
                }
            })
            """,
        )
        val callbackAdapter = WebPermissionAdapter(callbackScope)
        val callbackResult = callbackAdapter.requestNotificationPermission()
        assertEquals(NotificationPermissionState.Denied, callbackResult.state)
        assertFalse(callbackResult.appNotificationsEnabled)
    }

    @Test
    fun cameraAndMicrophoneStopProbeTracksAndMapDenialsCleanly() = runTest {
        val state = js(
            """
            (function () {
                var s = { stopped: 0, calls: 0 };
                s.scope = {
                    isSecureContext: true,
                    navigator: {
                        mediaDevices: {
                            getUserMedia: function () {
                                s.calls++;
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
        val granted = WebPermissionAdapter(state.scope)
        assertTrue(granted.request(Permission.CAMERA, Permission.MICROPHONE, Permission.GALLERY, Permission.STORAGE))
        assertEquals(2, state.calls)
        assertEquals(2, state.stopped)

        val deniedScope = js(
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
        val deniedResults = WebPermissionAdapter(deniedScope).requestOptional(Permission.CAMERA, Permission.MICROPHONE)
        assertEquals(PermissionResult.Denied.Forever, deniedResults[Permission.CAMERA])
        assertEquals(PermissionResult.Denied.Forever, deniedResults[Permission.MICROPHONE])

        val missingResults = WebPermissionAdapter(js("({ isSecureContext: true, navigator: {} })"))
            .requestOptional(Permission.CAMERA)
        assertIs<PermissionResult.Denied.Unknown>(missingResults[Permission.CAMERA])
    }

    @Test
    fun cancellingPendingGetUserMediaStopsLateFulfilledTracksAndPropagatesCancellation() = runTest {
        val state = js(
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
        var sawCancellation = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                WebPermissionAdapter(state.scope).request(Permission.CAMERA)
            } catch (cancelled: CancellationException) {
                sawCancellation = true
                throw cancelled
            }
        }
        job.cancel()
        job.join()
        assertTrue(sawCancellation)
        state.resolveStream()
        js("Promise.resolve()").unsafeCast<Promise<Any?>>().await()
        assertEquals(1, state.stopped)
    }
}
