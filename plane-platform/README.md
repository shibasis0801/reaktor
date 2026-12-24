# Platform plane

Platform connects applications to device, browser, and external service capabilities. Its adapters cover web views, media, location, health, notifications, and Google services.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `reaktor-devtools-compose` | Provides Compose UI bindings, screen capture, and platform semantics inspectors for `reaktor-devtools`. | public | experimental |
| `reaktor-web` | Hosts web content and handles navigation and messages between pages and the app. | public | experimental |
| `reaktor-media` | Provides camera, gallery, file picker, and media viewing adapters. | public | experimental |
| `reaktor-playback` | Controls audio playback and exposes player state. | public | experimental |
| `reaktor-pdf` | Extracts page text from PDF files, opens locked ones given their password, and says where each word sits (JVM, iOS). | public | experimental |
| `reaktor-pdf-box` | Reads PDFs on every Android version, with passwords and word positions, through PdfBox-Android (a few megabytes, so its own module). | public | experimental |
| `reaktor-location` | Provides location and map adapters, and finds phones close by over Bluetooth (`Nearby`; the app declares the Bluetooth permissions, and a phone that needs a permission the app left out reports `Unsupported`). | public | experimental |
| `reaktor-sensors` | Reads step counts and handles sensor access permissions. | public | experimental |
| `reaktor-health` | Reads daily steps and reads or records health sessions on supported platforms. | public | experimental |
| `reaktor-notification` | Defines shared notification adapters and dispatches notifications through the graph. | public | experimental |
| `reaktor-notification-fcm` | Connects apps to Firebase Cloud Messaging for push tokens and incoming messages. | public | experimental |
| `reaktor-notification-sealed` | Protects notification previews and opens them for display when allowed. | public | experimental |
| `reaktor-notification-listener` | Observes and filters notifications from other apps on Android. | public | experimental |
| `reaktor-notification-service` | Prepares previews and image attachments in an iOS notification service extension. | public | experimental |
| `reaktor-widget` | Draws home-screen widgets from a snapshot the app publishes. | public | experimental |
| `reaktor-google` | Connects to Pub/Sub and user-authorized Google APIs. | public | experimental |

## Allowed dependencies

- May use Origin, Data, Surface, Identity, Work, Cloud, and Observability.
- No other plane may use Platform.

## Start reading

- [WebView runtime](reaktor-web/README.md)
- [Notification graph](reaktor-notification/src/commonMain/kotlin/dev/shibasis/reaktor/notification/NotificationGraph.kt)

## Formal verification

Platform is **Tier C (excluded)** under the [Formal Verification Sandwich Guide](../formal/README.md). Do not create `formal/` directories in any `plane-platform/*` module: these modules wrap opaque Android, iOS, browser, and vendor SDKs (any cryptographic or sealing invariants belong in `plane-identity/reaktor-security/formal/`). Verify this plane with platform integration tests and device qualification flows.
