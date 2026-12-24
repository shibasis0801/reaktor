import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.*
import dev.shibasis.dependeasy.model.FileSet
import dev.shibasis.dependeasy.model.Targets

plugins { id("dev.shibasis.dependeasy.library") }

val clusterTooling = project(":reaktor-cluster").projectDir.resolve("tooling")
tasks.withType<org.gradle.language.jvm.tasks.ProcessResources>().matching { it.name == "jvmProcessResources" }.configureEach {
    from(clusterTooling) {
        include("gradle-lease", "remote_build.py", "remote_retention.py", "cluster_locations.py", "hosts_contract.py")
        into("dev/shibasis/reaktor/tooling/gradle-admission")
    }
}

library(namespace = "dev.shibasis.reaktor.mcp", targets = Targets.All) {
    val packageSources by webPackage(".")
    dependencies {
        common {
            commonSerialization(protobuf = false)
            api(Reaktor.GraphRuntime)
            implementation(Versions.Tooling.McpClient)
            implementation(Versions.Data.Okio)
        }
        jvm {
            implementation(Versions.Tooling.McpServer)
            api(Reaktor.Gate, Reaktor.Devices, Reaktor.Databases, Reaktor.Cloud, Reaktor.Code, Reaktor.Telemetry)
            implementation(Reaktor.Io, Reaktor.Hitl)
            api(Versions.Tooling.DependeasyModel)
            implementation(Versions.Tooling.Lsp)
            implementation(Versions.Data.SQLiteJdbc)
            implementation(Versions.Data.Postgres)
            implementation(Versions.Data.Neo4j)
            implementation(Versions.Tooling.Adb)
        }
        jvmTest {
            implementation(Versions.Server.WebFlux)
            implementation(Versions.Server.ReactorKotlin)
            implementation(Versions.Kotlin.CoroutinesReactor)
        }
    }
    val checkMcpTypeScript by typescript(kotlin = listOf(kotlinJsLibrary(Reaktor.Mcp)), tests = FileSet(listOf("ts/test/*.test.mjs")))
    val verifyMcpBoundary by boundary(
        groupPrefixes = listOf("androidx.compose", "org.jetbrains.compose", "org.jetbrains.skiko", "ai.bestbuds"),
        modules = listOf("kernel", "engine", "app", "design", "reaktor-ui", "reaktor-graph"),
        reason = "MCP has frontend or product dependencies",
        description = "Keeps the agent door, its interactors and their JVM clients independent of GUI and closed product modules.",
    )
}
