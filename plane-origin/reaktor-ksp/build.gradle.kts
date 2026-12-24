import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.toolchain.ToolchainVersions

plugins { id("dev.shibasis.dependeasy.jvm") }

library(bytecode = 21) {
    dependencies {
        implementation(Versions.Tooling.KspApi)
        testImplementation(kotlin("test"))
        testImplementation("com.google.devtools.ksp:symbol-processing-aa-embeddable:${ToolchainVersions.Ksp}")
        testImplementation("com.google.devtools.ksp:symbol-processing-common-deps:${ToolchainVersions.Ksp}")
    }
}
