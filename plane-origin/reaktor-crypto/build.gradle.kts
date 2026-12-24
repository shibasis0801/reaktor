import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.planes.Plane
import dev.shibasis.dependeasy.planes.ReaktorPlanes
import org.gradle.api.artifacts.ProjectDependency

plugins { id("dev.shibasis.dependeasy.library") }

val higherModules = ReaktorPlanes.modules.filter { it.plane != Plane.Origin && it.module != project.name }
    .map { it.module }

// Apply Origin rules to each target's declarations, including platform-only dependencies.
configurations.configureEach {
    dependencies.configureEach {
        if (name in higherModules && (this is ProjectDependency || group == ReaktorPlanes.group)) {
            error("Origin cryptography cannot depend on $name")
        }
    }
}

library(namespace = "dev.shibasis.reaktor.crypto", targets = Targets.All) {
    sources(directory = "src/jvmShared/kotlin", targets = Targets.Android + Targets.Jvm)
    val verifyOriginBoundary by boundary(
        modules = higherModules,
        reason = "Origin primitives cannot depend on higher Reaktor planes",
    )
    dependencies {
        common { implementation(Versions.Kotlin.CoroutinesCore) }
        apple { implementation("dev.whyoleg.cryptography:cryptography-provider-cryptokit:0.6.0") }
        android { implementation("org.bouncycastle:bcprov-jdk18on:1.86") }
        commonTest { implementation(Versions.Kotlin.CoroutinesTest) }
    }
}
