import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonKoin
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.*
import dev.shibasis.dependeasy.model.Compose
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.web.pnpm.kotlinWrappers
import dev.shibasis.dependeasy.web.pnpm.react

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.navigation", targets = Targets.All, ui = Compose()) {
    val packageSources by webPackage("ts")
    val generateBindings by bindings()
    val buildTypeScript by typescript(directory = "ts", configuration = "tsconfig.json", output = "dist", kotlin = listOf(kotlinJsLibrary(Reaktor.Graph)))
    dependencies {
        common {
            api(Reaktor.GraphRuntime)
            api(Versions.Compose.Runtime)
            api(Versions.Compose.Foundation)
            api(Versions.Compose.Material3)
            api(Versions.Compose.MaterialIcons)
            api(Versions.Compose.BackHandler)
            commonKoin()
        }
        web {
            api(Versions.Compose.NavigationEvent)
            kotlinWrappers()
            react()
        }
        android { api(Versions.Android.ActivityCompose) }
        jvm {
            api(Versions.Compose.Desktop)
        }
    }
}

val proofRoot = layout.projectDirectory.dir("../../formal")
extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
    sourceSets.named("jvmTest") { kotlin.srcDir(proofRoot.dir("jvm")) }
}

tasks.withType<Test>().configureEach {
    inputs.file(proofRoot.file("traces/session-slot.jsonl"))
    systemProperty("formal.root", proofRoot.asFile.absolutePath)
    systemProperty("formal.output", layout.buildDirectory.dir("formal").get().asFile.absolutePath)
}
