import dev.shibasis.dependeasy.bootstrap.publishBootstrapOutputs
import dev.shibasis.dependeasy.toolchain.BuildLibraries

plugins {
    id("org.gradle.kotlin.embedded-kotlin")
    `java-library`
    `maven-publish`
}

dependencies {
    compileOnly("dev.detekt:detekt-api:${BuildLibraries.Detekt}")
    testImplementation("dev.detekt:detekt-api:${BuildLibraries.Detekt}")
    testImplementation("dev.detekt:detekt-test:${BuildLibraries.Detekt}")
    testImplementation(kotlin("test-junit5", embeddedKotlinVersion))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

publishing {
    publications.create<MavenPublication>("styleRules") {
        from(components["java"])
    }
}

tasks.test {
    useJUnitPlatform()
}

publishBootstrapOutputs()
