import dev.shibasis.dependeasy.bootstrap.publishBootstrapOutputs
import dev.shibasis.dependeasy.toolchain.BuildLibraries
import java.time.Duration

plugins { `kotlin-dsl`; `maven-publish` }

val fixtureToolchain = configurations.create("fixtureToolchain")
val styleRulesBundle = configurations.create("styleRulesBundle") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
repositories.maven(BuildLibraries.GradleToolingRepository) { content { includeModule("org.gradle", "gradle-tooling-api") } }

dependencies {
    compileOnly(project(path = projects.toolchain.path, configuration = "runtimeElements"))
    implementation(projects.model)
    styleRulesBundle(projects.styleRules)
    implementation("org.gradle:gradle-tooling-api:${gradle.gradleVersion}")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:${BuildLibraries.Serialization}")
    testImplementation(project(path = projects.toolchain.path, configuration = "runtimeElements"))
    fixtureToolchain(project(path = projects.toolchain.path, configuration = "runtimeElements"))
    testImplementation(gradleTestKit())
    testImplementation(kotlin("test-junit5", embeddedKotlinVersion))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

gradlePlugin {
    mapOf(
        "compose-library" to "ComposeLibraryPlugin",
        "compose-application" to "ComposeApplicationPlugin",
        "browser" to "BrowserPlugin",
        "desktop-app" to "ComposeJvmPlugin",
        "jvm" to "JvmPlugin",
        "cli" to "CliPlugin",
        "spring-application" to "SpringApplicationPlugin",
        "pipeline" to "PipelinePlugin",
        "workspace" to "WorkspacePlugin",
        "library" to "LibraryPlugin",
        "multiplatform-library" to "MultiplatformLibraryPlugin",
        "application" to "ApplicationPlugin",
        "web-app" to "WebAppPlugin",
        "load-tests" to "LoadTestsPlugin",
        "apple-app" to "AppleAppPlugin",
        "apple-library" to "AppleLibraryPlugin",
        "worker-fleet" to "WorkerFleetPlugin",
        "device-tests" to "DeviceTestsPlugin",
        "style" to "StylePlugin",
    ).forEach { (name, implementation) ->
        plugins.create(name) {
            id = "dev.shibasis.dependeasy.$name"
            implementationClass = "dev.shibasis.dependeasy.plugins.$implementation"
        }
    }
}

tasks.named<Copy>("processResources") {
    from(styleRulesBundle) {
        into("META-INF/dependeasy")
        rename { "reaktor-style-rules.jar" }
    }
}

tasks.pluginUnderTestMetadata { pluginClasspath.from(fixtureToolchain) }
tasks.test {
    useJUnitPlatform()
    workingDir(rootDir)
    inputs.dir(rootProject.file("checks"))
    timeout.set(Duration.ofMinutes(30))
}

publishBootstrapOutputs()
