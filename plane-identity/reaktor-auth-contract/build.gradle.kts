import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Targets

plugins { id("dev.shibasis.dependeasy.library") }

// The sign-in contract: the AuthService operations and the types they carry, with no logic and no
// UI. reaktor-auth builds on it, so callers see the same packages, and a headless host can serve it
// without taking Compose along.
library(namespace = "dev.shibasis.reaktor.auth.contract", targets = Targets.All) {
    dependencies { common { api(Reaktor.AuthCore, Reaktor.Core, Reaktor.Service) } }
    val verifyAuthContractBoundary by boundary(
        groupPrefixes = listOf("androidx.compose", "org.jetbrains.compose", "org.jetbrains.skiko"),
        modules = listOf("reaktor-auth", "reaktor-ui", "reaktor-graph", "reaktor-graph-runtime", "reaktor-db", "kernel", "engine"),
        reason = "The auth contract must stay headless so a Worker or a server can serve it")
}
