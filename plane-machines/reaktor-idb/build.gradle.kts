import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.Versions

plugins { id("dev.shibasis.dependeasy.jvm") }

library(bytecode = 21) {
    protobuf("idb.proto")
    dependencies {
        implementation(Versions.Kotlin.CoroutinesCore)
        implementation(Versions.Tooling.GrpcNettyShaded)
        testImplementation(kotlin("test"))
    }
}

tasks.register("jvmTest") {
    group = "verification"
    description = "Runs the companion JVM tests."
    dependsOn(tasks.named("test"))
}
