# Reaktor WebView runtime

Graph-owned web sessions, local resource bundles and a typed JavaScript bridge. Priority targets are macOS, Android, iOS and browser iframes. Desktop uses [webview/webview](https://github.com/webview/webview) through Reaktor's C++ ABI 3 and JNI. `reaktor-ffi` can reuse the boundary later. The [runtime plan and diagrams](https://reaktor.build/docs/reaktor-webview) document platform limits and rollout gates.

`reaktor-web` depends on `reaktor-graph-runtime` and `reaktor-ui`. Its Compose adapter, `ReaktorWebView`, lives in `dev.shibasis.reaktor.web`, and `MediaViewer` in `dev.shibasis.reaktor.web.media`.

```kotlin
val runtime = graph.Node { WebRuntime(it) }
val bridge = graph.Node {
    WebBridge(it, documentService, grants, authorize = ::authorizeDocumentOperation)
}
val app = WebApp("document", "v1", documentAssets + WebBridgeAssets,
    requiredFeatures = setOf(WebFeature.Bundles, WebFeature.Bridge))

ReaktorWebView(runtime, WebContent.Bundle(app), state = rememberWebViewState(), bridge = bridge)
```

Use the graph factory to attach nodes. `WebRuntime.open(host, options, bridge)` creates a session without UI dependencies. Sessions expose immutable navigation state, evaluation results, focus, history, zoom, reload and download notifications where supported. `features`, `requireFeature` and `WebApp.requiredFeatures` produce explicit `WebUnavailable` results for missing capabilities. Graph closure, detach and view disposal release sessions and channels.

Native bundles load directly from resource manifests: Android intercepts a private HTTPS app origin; Apple uses a WK custom scheme. Assets carry MIME/CSP and are bounded to 8 MiB each and 64 MiB per bundle. Paths reject traversal and ambiguous escaping. `WebAssets` owns copied bytes. Custom schemes do not promise HTTPS secure-context or worker parity.

Browser bundles use `WebApp.browserUrl` on an HTTPS origin dedicated to the app/revision, separate from the parent. Deploy the entrypoint, assets and `WebBridgeAssets` there with the app CSP and appropriate `frame-ancestors`. Choose `WebViewOptions(profile = WebProfile.Browser)`. The iframe's exact origin, frame, fresh token and private MessagePort establish the channel. Opaque remote/HTML frames get no bridge. Same-origin privileged bundles are rejected; browser storage/cookies follow browser partitioning rather than native profiles. The opaque-sandbox service-worker experiment was removed because browsers do not control those frames with a service worker.

The TypeScript SDK supports `window.reaktor.invoke(operation, payload, {signal, traceId})` and `subscribe(operation, listener, signal)`. It uses existing typed `Service` operation/schema descriptors. Hosts provide `WebGrant` and a mandatory authorization callback; JavaScript cannot supply its principal, workspace or environment. Revocation/navigation cancels pending work and subscriptions. Transport limits are 32 pending operations, 64 KiB messages, JSON depth 64 and 15-second deadlines; mutations are never replayed after renderer recovery.

Media, geolocation, popup and file chooser access defaults to denial. Native clipboard/files/shell/deploy permissions must pass through approved host services. External developer tools inspect debug WebViews where a public in-app inspector API is unavailable.

Desktop native commands run on the platform thread. macOS uses an unshown staging window and reparents upstream's NSView container into the matched AWT window's content view. The separate browser-controller handle supplies WKWebView. The parent remains retained until queued native teardown completes. Commands are queued before AppKit dispatch so the EDT never waits on AppKit. Standard macOS editing actions route to the focused WKWebView. The Compose fixture exercises Select All and Unicode paste with debugging disabled. Removing and reattaching the AWT panel creates a fresh session. URL changes reuse the existing host.

Compose and standalone desktop views use `DesktopBounds.onDisplay` to convert the page and its visible clip to native coordinates. UI zoom changes the explicit page scale while the default scale leaves browser zoom under manual control. A held or covered macOS view uses its last captured frame and retains the underlying page and session.

Run the relevant Gradle tasks through the Reaktor build kernel for project `reaktor`.

- Use `:reaktor-web:jvmTest` for JVM contracts and lifecycle tests and `:reaktor-web:testWebBridge` for the TypeScript bridge.
- Use `:reaktor-web:verifyStyle` to check Kotlin style.
- Platform compile tasks include `:reaktor-web:compileKotlinJvm`, `:reaktor-web:compileKotlinJs`, `:reaktor-web:compileDebugKotlinAndroid` and `:reaktor-web:compileKotlinIosArm64`.
- Build the Android instrumented fixture with `:reaktor-web:assembleDebugAndroidTest`.

Real-window fixtures are `DesktopWebViewProbeKt` and `ComposeWebViewProbeKt`. Their classpaths are exported by `jvmDesktopWebViewProbeClasspath` and `jvmComposeWebViewProbeClasspath`. Translate worker checkout paths to local copies and launch compiled classes on the UI Mac with Java 25 and `--enable-native-access=ALL-UNNAMED`. Do not launch their windows on the worker.

The Android instrumentation fixture runs on a connected phone. The opt-in iOS test framework uses `-Preaktor.web.deviceProbe=true :reaktor-web:linkWebViewProbeDebugFrameworkIosArm64`; its Swift device host is in `native/device-probe`, and its Kotlin entrypoint is in `iosTest`. It does not replace a product app. `BrowserWebViewProbe.kt` exports the separate-origin iframe fixture for local acceptance.

Use `DesktopWebViewProbeKt --viewport` on a macOS desktop to check CSS sizing, large snapshots, persistent profile isolation and clipping. Live desktop tests require a matching native library. Run platform-specific compilation and window checks on each target OS before release.
