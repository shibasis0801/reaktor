# reaktor-core

> **Stability: Stable**

`reaktor-core` is the lowest shared runtime layer in Reaktor. Higher layers use its shared primitives.

## Foundation contracts

- Use `stableNodeId(parentPath, name)` for a declared node. A runtime activation ID changes across launches.
- Inject `Clock` into owners of deadlines, caches and logical readings. Use `SystemClock` by default and
  `TestClock` for deterministic replay.
- Return Kotlin `Result` from fallible operations. Use `runCatchingCancellable` to propagate cancellation.
  `StatusCode` and `ErrorMessage` are serialized service metadata.
- Keep jobs in the caller's scope. `Dispatch` selects a dispatcher and accepts the owner's scope at launch.
- Give each host a `DependencyScope` and close it on teardown. The shared `Feature` receiver serves existing adapters.
  Clearing a scope releases slot references. The installer remains responsible for closing its resources.

## Platforms

Android, iOS, JVM and JavaScript.

## Dependencies

- `kotlinx-coroutines` - Structured concurrency
- `kotlinx-serialization` - JSON serialization
- `kotlinx-datetime` - Date/time utilities
- `atomicfu` - Lock-free thread safety
- `kotlinx-collections-immutable` - Persistent collections
- `kermit` - Cross-platform logging

## Dependency direction

Core supplies primitives shared by higher layers. Place new platform integrations and service contracts in
their owning modules. The Gradle placement check and `verifyOriginBoundary` guard the dependency direction.
