# reaktor-secrets

`reaktor-secrets` is the shared secrets boundary for Reaktor targets.

- Common code owns redacting `Secret<T>`, provider-neutral `SecretRef`, `KeyProtection` policy
  contracts, `SecretStore`, `TieredVault`, and the global `Feature.Secrets` / `Feature.deviceVault` slots.
- JVM targets use `JvmGcpSecretManagerStore` (Google ADC or supplied `GoogleCredentials`),
  `DesktopKeychainVault`, and `EncryptedGitVault`.
- JS targets use `WebGcpSecretManagerStore` when they have a bearer token provider, or a
  runtime-specific adapter such as the Cloudflare binding store.

GCP Secret Manager is the canonical server source of truth. Runtime surfaces that cannot safely
hold privileged GCP credentials should consume short-lived tokens or OS-backed vaults (`Keychain` /
`Keystore`), not bundled service-account files.

## Target model

| Surface | Runtime path |
| --- | --- |
| JVM server / desktop tools / k3s jobs | `JvmGcpSecretManagerStore` with ADC, workload identity, or supplied `GoogleCredentials`; `DesktopKeychainVault` for desktop OS keychains. |
| Cloudflare Workers | GCP Secret Manager as source of truth, synced into Worker secret bindings. |
| Browser JS tools | `WebGcpSecretManagerStore` only with a scoped token provider; do not ship service-account JSON to browsers. |
| Android / iOS app clients | Do not fetch privileged backend secrets directly. Use `AndroidKeystoreVault` / `DarwinKeychainVault` for device secrets. |

## JVM

```kotlin
val store = JvmGcpSecretManagerStore(defaultProjectId = "my-gcp-project")
val secret = store.getSecret(store.ref("service-client-secret")).getOrThrow()
```

## Provider-neutral refs

```kotlin
val gcp = SecretRef.gcp("my-gcp-project", "api-token", "latest")
val keychain = SecretRef.keychain("dev.reaktor.desktop", "signing-key")
val keystore = SecretRef.keystore("dev.reaktor.mobile", "device-key")
```

## Device custody and recovery

Use `DesktopKeychainVault(service, MacOsKeychainBackend(service))` on macOS. The native backend lives
in `dev.shibasis.reaktor.security` so headless secret stores stay independent of desktop auth.
It uses device-only generic passwords for background credentials. It rejects hardware and presence
claims. The new `vault-v2:` account prefix isolates records from legacy CLI entries whose tier was
only a comment. Re-enroll legacy credentials through the native store.

Use a pinned positive generation with `PlatformSecurity.secretBox(handle)`. To rotate, call
`source.rotateTo(destination, type, id, sealed, aad)` for each record. Save the verified replacements
before deleting the old root. During recovery, select the original generation from the trusted
record mapping. Opening an existing record never generates a missing key.

Android 11+ `HardwareReceiptKey` keeps ES256 signing keys in Android Keystore. Pin the public key
returned by explicit enrollment. For strong biometry pass the prepared signature to BiometricPrompt
and return its authenticated signature. Recovery after loss requires a fresh generation and pin.
