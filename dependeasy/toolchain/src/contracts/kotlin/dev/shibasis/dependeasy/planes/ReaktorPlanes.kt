package dev.shibasis.dependeasy.planes

import dev.shibasis.dependeasy.planes.ModuleProfile.All
import dev.shibasis.dependeasy.planes.ModuleProfile.Core
import dev.shibasis.dependeasy.planes.Plane.Agentic
import dev.shibasis.dependeasy.planes.Plane.Build
import dev.shibasis.dependeasy.planes.Plane.Cloud
import dev.shibasis.dependeasy.planes.Plane.Data
import dev.shibasis.dependeasy.planes.Plane.Identity
import dev.shibasis.dependeasy.planes.Plane.Machines
import dev.shibasis.dependeasy.planes.Plane.Observability
import dev.shibasis.dependeasy.planes.Plane.Origin
import dev.shibasis.dependeasy.planes.Plane.Platform
import dev.shibasis.dependeasy.planes.Plane.Surface
import dev.shibasis.dependeasy.planes.Plane.Views
import dev.shibasis.dependeasy.planes.Plane.Work
import dev.shibasis.dependeasy.planes.Stage.Experimental
import dev.shibasis.dependeasy.planes.Visibility.Public
import dev.shibasis.dependeasy.planes.ModuleProfile.Platform as PlatformPack

object ReaktorPlanes : PlaneTable(
    build = "reaktor",
    group = "dev.shibasis",
    modules = listOf(
        Placement("reaktor-core", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-v3", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-state", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-graph-port", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-graph-runtime", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-actor", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-graph", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-service", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-io", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-rffi", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-ffi", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-struct", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-ksp", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-compiler-plugin", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-crypto", Origin, Public, Experimental, profile = Core),
        Placement("reaktor-db", Data, Public, Experimental, profile = Core),
        Placement("reaktor-databases", Data, Public, Experimental, profile = Core),
        Placement("reaktor-surface", Surface, Public, Experimental, profile = Core),
        Placement("reaktor-surface-compose", Surface, Public, Experimental, profile = Core),
        Placement("reaktor-ui", Surface, Public, Experimental, profile = Core),
        Placement("reaktor-tactile", Surface, Public, Experimental, profile = All),
        Placement("compose-flow", Views, Public, Experimental, profile = Core),
        Placement("reaktor-blueprint", Views, Public, Experimental, profile = Core),
        Placement("reaktor-code-editor", Views, Public, Experimental, profile = Core),
        Placement("reaktor-auth-core", Identity, Public, Experimental, profile = Core),
        Placement("reaktor-auth-contract", Identity, Public, Experimental, profile = Core),
        Placement("reaktor-auth", Identity, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-secrets", Identity, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-security", Identity, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-unlock", Identity, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-work", Work, Public, Experimental, profile = Core),
        Placement("reaktor-work-graph", Work, Public, Experimental, profile = Core),
        Placement("reaktor-docs", Work, Public, Experimental, profile = Core),
        Placement("reaktor-gate", Work, Public, Experimental, profile = Core),
        Placement("reaktor-hitl", Work, Public, Experimental, profile = Core),
        Placement("reaktor-mcp", Agentic, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-conductor", Agentic, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-exemplar", Agentic, Public, Experimental, profile = Core),
        Placement("reaktor-code", Build, Public, Experimental, profile = Core),
        Placement("reaktor-cluster", Machines, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-idb", Machines, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-devices", Machines, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-cloud", Cloud, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-cloudflare", Cloud, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-web", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-media", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-playback", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-pdf", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-pdf-box", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-location", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-sensors", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-health", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-notification", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-notification-fcm", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-notification-sealed", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-notification-listener", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-notification-service", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-widget", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-google", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-devtools-compose", Platform, Public, Experimental, profile = PlatformPack),
        Placement("reaktor-telemetry", Observability, Public, Experimental, profile = Core),
        Placement("reaktor-performance", Observability, Public, Experimental, profile = Core),
        Placement("reaktor-devtools", Observability, Public, Experimental, profile = Core),
        Placement("reaktor-analytics", Observability, Public, Experimental, profile = PlatformPack),
    ),
    moduleExemptions = mapOf(
        "reaktor-exemplar" to setOf(Surface),
    ),
)
