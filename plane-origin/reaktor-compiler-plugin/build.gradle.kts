import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.components.library
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins { id("dev.shibasis.dependeasy.jvm") }

library(bytecode = 21) {
    dependencies {
        compileOnly(Versions.Kotlin.CompilerEmbeddable)
        testImplementation(Versions.Kotlin.CompilerEmbeddable)
        testImplementation(kotlin("test"))
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions.freeCompilerArgs.add("-Xcontext-parameters")
}
