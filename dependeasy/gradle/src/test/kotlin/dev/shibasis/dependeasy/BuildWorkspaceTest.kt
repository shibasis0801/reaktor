package dev.shibasis.dependeasy

import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.workspace.ArtifactSetKernel
import dev.shibasis.dependeasy.model.workspace.DeployKernel
import dev.shibasis.dependeasy.model.workspace.VerificationKernel
import dev.shibasis.dependeasy.workspace.declarationScript
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class BuildWorkspaceTest {
    @TempDir lateinit var directory: File

    @Test fun `delivery gates migration publication and lane execution through typed outputs`() {
        directory.resolve("settings.gradle.kts").writeText("""
            rootProject.name = "deliveryFixture"
            enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
            include(":payload")
        """.trimIndent())
        directory.resolve("payload").mkdir()
        directory.resolve("payload/build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.model.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            abstract class EffectProof : DefaultTask() {
                @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val gate: RegularFileProperty
                @get:OutputFile abstract val result: RegularFileProperty
                @TaskAction fun write() {
                    check(gate.get().asFile.readText().contains(":pr"))
                    result.get().asFile.apply { parentFile.mkdirs(); writeText("complete") }
                }
            }
            fun proof(name: String, kind: OutputKind) {
                val task = tasks.register<EffectProof>(name) {
                    gate.set(rootProject.layout.buildDirectory.file("dependeasy/completed/pr.txt"))
                    result.set(layout.buildDirectory.file(name + ".txt"))
                }
                publishOutput(kind, task.flatMap { it.result }, producer = task)
            }
            proof("migration", OutputKind.DatabaseMigration)
            proof("publication", OutputKind.PublishedModules)
            proof("packageApp", OutputKind.WorkerBundle)
        """.trimIndent())
        directory.resolve("fastlane").mkdir()
        directory.resolve("fastlane/run.sh").apply {
            writeText("#!/bin/sh\ntest -f payload/build/publication.txt || exit 3\nprintf '%s' \"\$*\" > build/lane.txt\n")
            setExecutable(true)
        }
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.model.*
            plugins { id("dev.shibasis.dependeasy.workspace") }
            workspace {
                val Allowed = BuildOption.boolean("releaseFeature")
                val pr by verify()
                delivery(after = pr) {
                    val schema by migrate(output(projects.payload, OutputKind.DatabaseMigration))
                    val registry by publish(output(projects.payload, OutputKind.PublishedModules)) { after(schema) }
                    val internalRelease by release(output(projects.payload, OutputKind.WorkerBundle), LaneHandle("fixture", "internal")) { after(registry); require(Allowed, false) }
                    val bundleRelease by release(listOf(output(projects.payload, OutputKind.WorkerBundle), output(projects.payload, OutputKind.PublishedModules)), LaneHandle("", "bundle"))
                }
            }
        """.trimIndent())
        fun run() = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("internalRelease", "exportBuildModel", "--configuration-cache", "--stacktrace").build()
        val rejected = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("internalRelease", "-PreleaseFeature=true", "--configuration-cache", "--stacktrace").buildAndFail()
        assertContains(rejected.output, "requires releaseFeature=false")
        assertNull(rejected.task(":internalReleaseLane"))
        assertFalse(directory.resolve("build/lane.txt").exists())
        assertFalse(directory.resolve("payload/build/publication.txt").exists())
        val leaf = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments(":payload:publication", "exportBuildModel", "--configuration-cache", "--stacktrace").build()
        assertEquals(org.gradle.testkit.runner.TaskOutcome.SUCCESS, leaf.task(":payload:migration")?.outcome)
        assertEquals("complete", directory.resolve("payload/build/publication.txt").readText())
        val leafModel = BuildModelReader.read(directory)
        assertTrue(leafModel.edges.any { it is Edge.After && it.from == NodeId("deliveryFixture", ":payload", "publication") &&
            it.to == NodeId("deliveryFixture", ":", "schema") })
        val first = run()
        assertEquals(org.gradle.testkit.runner.TaskOutcome.SUCCESS, first.task(":internalReleaseLane")?.outcome)
        assertEquals("fixture internal", directory.resolve("build/lane.txt").readText())
        val model = BuildModelReader.read(directory)
        assertEquals(NodeKind.Deploy, model.nodes.single { it.id.name == "schema" }.kind)
        assertEquals(NodeKind.Release, model.nodes.single { it.id.name == "registry" }.kind)
        assertEquals(NodeKind.Release, model.nodes.single { it.id.name == "internalRelease" }.kind)
        assertTrue(model.nodes.single { it.id.name == "internalReleaseLane" }.kernel?.spec is KernelSpec.ExternalCommand)
        assertEquals(2, assertIs<KernelSpec.WorkspaceNode>(model.nodes.single { it.id.name == "bundleRelease" }.kernel?.spec).consumes.size)
        gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("bundleRelease", "--configuration-cache", "--stacktrace").build()
        assertEquals("bundle", directory.resolve("build/lane.txt").readText())
        assertContains(run().output, "Reusing configuration cache")
    }

    @Test fun `a release cannot consume an output its gate already builds`() {
        directory.resolve("settings.gradle.kts").writeText("""
            rootProject.name = "gateFixture"
            enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
            include(":payload")
        """.trimIndent())
        directory.resolve("payload").mkdir()
        directory.resolve("payload/build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.model.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            abstract class Step : DefaultTask() {
                @get:OutputFile abstract val result: RegularFileProperty
                @TaskAction fun write() { result.get().asFile.apply { parentFile.mkdirs(); writeText(name) } }
            }
            val bundle = tasks.register<Step>("bundle") { result.set(layout.buildDirectory.file("bundle.txt")) }
            val measurements = tasks.register<Step>("measurements") { dependsOn(bundle); result.set(layout.buildDirectory.file("measurements.txt")) }
            val budget = tasks.register<Step>("budget") { dependsOn(measurements); result.set(layout.buildDirectory.file("budget.txt")) }
            publishOutput(OutputKind.WorkerBundle, bundle.flatMap { it.result }, producer = bundle)
            publishOutput(OutputKind.VerificationResults, budget.flatMap { it.result }, producer = budget)
        """.trimIndent())
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.model.*
            plugins { id("dev.shibasis.dependeasy.workspace") }
            workspace {
                val pr by verify { include(output(projects.payload, OutputKind.VerificationResults)) }
                delivery(after = pr) {
                    val shipped by release(output(projects.payload, OutputKind.WorkerBundle), LaneHandle("fixture", "internal"))
                }
            }
        """.trimIndent())
        fun run(vararg tasks: String) = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments(*tasks, "--configuration-cache", "--stacktrace")
        val rejected = run("pr").buildAndFail()
        assertContains(rejected.output, "gateFixture:shipped consumes an output of :payload:bundle, which its gate gateFixture:pr already builds")
        assertFalse(rejected.output.contains("Circular dependency"))
        assertFalse(directory.resolve("payload/build/bundle.txt").exists())
        run("exportBuildModel").build()
        assertEquals(NodeKind.Release, BuildModelReader.read(directory).nodes.single { it.id.name == "shipped" }.kind)
    }

    @Test fun `workspace story composes owned roles and gates delivery with a reusable configuration`() {
        storyFixture()
        fun run() = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("backend", "everything", "exportBuildModel", "--parallel", "--configuration-cache", "--stacktrace").build()
        val passive = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("exportBuildModel", "--configuration-cache", "--stacktrace").build()
        assertTrue(passive.tasks.none { it.path.endsWith("Part") })
        val passiveBackend = BuildModelReader.read(directory).nodes.single { it.id.name == "backend" }
        assertEquals(listOf("pr", "deliveryReady"), assertIs<KernelSpec.WorkspaceNode>(passiveBackend.kernel?.spec).after.map { it.name })
        val first = run()
        assertNotNull(first.task(":web:deployPart"))
        assertEquals("complete", directory.resolve("web/build/deployed.txt").readText())
        val model = BuildModelReader.read(directory)
        val pr = model.nodes.single { it.id.name == "pr" }
        val backend = model.nodes.single { it.id.name == "backend" }
        val everything = model.nodes.single { it.id.name == "everything" }
        assertEquals(NodeKind.Verification, pr.kind)
        assertEquals(NodeKind.Deploy, backend.kind)
        assertEquals(NodeKind.ArtifactSet, everything.kind)
        assertEquals("dev.shibasis.dependeasy.model.workspace.VerificationKernel", pr.kernel?.className)
        val spec = assertIs<KernelSpec.WorkspaceNode>(backend.kernel?.spec)
        val deliveryReady = model.nodes.single { it.id.name == "deliveryReady" }
        assertEquals(listOf(pr.id, deliveryReady.id), spec.after)
        assertTrue(deliveryReady.declaredAt?.callPath.orEmpty().any { it.symbol?.endsWith(".ready") == true })
        assertTrue(deliveryReady.declaredAt?.callPath.orEmpty().all { it.callPath.isEmpty() })
        assertTrue(first.tasks.indexOfFirst { it.path == ":deliveryReady" } < first.tasks.indexOfFirst { it.path == ":web:deployPart" })
        assertTrue(model.edges.any { it is Edge.After && it.from == backend.id && it.to == deliveryReady.id })
        assertEquals(60_000, spec.run.timeoutMillis)
        assertEquals(ExecutionHost.Local, backend.host.execution)
        assertContains(DeployKernel.plan(spec), pr.id)
        assertEquals(spec.after, DeployKernel.producerGates(spec))
        assertEquals("dev.shibasis.dependeasy.model.workspace.DeployKernel", backend.kernel?.className)
        assertEquals("dev.shibasis.dependeasy.model.workspace.ArtifactSetKernel", everything.kernel?.className)
        assertEquals(setOf(":shared"), assertIs<KernelSpec.WorkspaceNode>(pr.kernel?.spec).consumes.map { it.project }.toSet())
        assertEquals(setOf(":shared", ":web"), assertIs<KernelSpec.WorkspaceNode>(everything.kernel?.spec).consumes.map { it.project }.toSet())
        assertEquals(listOf(":web"), spec.consumes.map { it.project })
        for (node in listOf(pr, everything, backend)) {
            val consumed = assertIs<KernelSpec.WorkspaceNode>(node.kernel?.spec).consumes
            assertEquals(consumed.toSet(), model.edges.filterIsInstance<Edge.Consumes>().filter { it.from == node.id }.map { it.to }.toSet())
            assertTrue(consumed.all { id -> model.nodes.any { it.id == id } })
        }
        assertTrue(model.edges.any { it is Edge.After && it.from == backend.id && it.to == pr.id })
        assertEquals(3, listOf(pr, backend, everything).map { it.declaredAt }.toSet().size)
        val encoded = directory.resolve(BuildModelReader.RelativePath).readText()
        assertContains(run().output, "Reusing configuration cache")
        assertEquals(encoded, directory.resolve(BuildModelReader.RelativePath).readText())
        directory.resolve("build.gradle.kts").appendText("\nworkspace { val required by verify(projects.web) }\n")
        val missing = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("required", "--configuration-cache", "--stacktrace").buildAndFail()
        assertContains(missing.output, "WorkspaceCompletion:Verify")
    }

    @Test fun `a failed story verification prevents its component deployment`() {
        storyFixture()
        val failed = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("backend", "-PfailCheck=true", "--parallel", "--configuration-cache", "--stacktrace").buildAndFail()
        assertContains(failed.output, "Verification rejected")
        assertNull(failed.task(":web:deployPart"))
        assertFalse(directory.resolve("web/build/deployed.txt").exists())
    }

    @Test fun `verification scope rejects a shipping tool at compilation`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"fixture\"")
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.model.*
            plugins { id("dev.shibasis.dependeasy.workspace") }
            workspace { val pr by verify { fastlane(IosLane.BuildRelease) } }
        """.trimIndent())
        val failed = gradleRunner().withProjectDir(directory).withPluginClasspath().withArguments("help").buildAndFail()
        assertContains(failed.output, "Unresolved reference")
        assertContains(failed.output, "fastlane")
    }

    private fun storyFixture() {
        directory.resolve("settings.gradle.kts").writeText("""
            rootProject.name = "fixture"
            enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")
            include(":shared", ":web")
        """.trimIndent())
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.model.*
            import kotlin.time.Duration.Companion.minutes
            import dev.shibasis.dependeasy.workspace.WorkspaceScope
            plugins { id("dev.shibasis.dependeasy.workspace") }
            fun WorkspaceScope.ready() = verify()
            workspace {
                val app = product(shared = projects.shared) { services(projects.web); packages(projects.shared) }
                val pr by verify(app, role = Workspace.Verify)
                val deliveryReady by ready()
                val everything by artifacts(app, role = Workspace.Build)
                delivery(after = pr, run = Run.onLocal().timeout(1.minutes)) {
                    val backend by deploy(app.services)
                    backend.after(deliveryReady)
                }
            }
        """.trimIndent())
        listOf("shared", "web").forEach { name ->
            directory.resolve(name).mkdir()
            directory.resolve("$name/build.gradle.kts").writeText("""
                import dev.shibasis.dependeasy.handles.*
                import dev.shibasis.dependeasy.model.*
                plugins { id("dev.shibasis.dependeasy.pipeline") }
                @CacheableTask
                abstract class Proof : DefaultTask() {
                    @get:Input abstract val rejected: Property<Boolean>
                    @get:OutputFile abstract val marker: RegularFileProperty
                    @TaskAction fun write() {
                        check(!rejected.get()) { "Verification rejected" }
                        marker.get().asFile.apply { parentFile.mkdirs(); writeText("complete") }
                    }
                }
                @CacheableTask
                abstract class Deployment : DefaultTask() {
                    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val gate: RegularFileProperty
                    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val lateGate: RegularFileProperty
                    @get:OutputFile abstract val marker: RegularFileProperty
                    @TaskAction fun write() {
                        check(gate.get().asFile.readText().contains(":pr"))
                        check(lateGate.get().asFile.readText().contains(":deliveryReady"))
                        marker.get().asFile.apply { parentFile.mkdirs(); writeText("complete") }
                    }
                }
                val proof = tasks.register<Proof>("checkPart") {
                    rejected.set(providers.gradleProperty("failCheck").map(String::toBoolean).orElse(false))
                    marker.set(layout.buildDirectory.file("verified.txt"))
                }
                val packaged = tasks.register<Proof>("packagePart") {
                    rejected.set(false)
                    marker.set(layout.buildDirectory.file("packaged.txt"))
                }
                val deployed = tasks.register<Deployment>("deployPart") {
                    gate.set(rootProject.layout.buildDirectory.file("dependeasy/completed/pr.txt"))
                    lateGate.set(rootProject.layout.buildDirectory.file("dependeasy/completed/deliveryReady.txt"))
                    marker.set(layout.buildDirectory.file("deployed.txt"))
                }
                if (project.name == "shared") publishOutput(OutputKind.WorkspaceCompletion, proof.flatMap { it.marker }, Workspace.Verify, producer = proof)
                publishOutput(OutputKind.WorkspaceCompletion, packaged.flatMap { it.marker }, Workspace.Build, producer = packaged)
                if (project.name == "web") dependeasy.workspace {
                    val deployment by artifacts { include(node(deployed)) }
                    val fleet by artifacts(role = Workspace.Deploy) { include(deployment) }
                }
            """.trimIndent())
        }
    }

    @Test fun `declaration inputs exclude agent worktrees and linked directories`(@TempDir external: File) {
        external.resolve("build.gradle.kts").writeText("error(\"Unrelated checkout\")")
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"fixture\"")
        directory.resolve("build.gradle.kts").writeText("plugins { id(\"dev.shibasis.dependeasy.pipeline\") }")
        val agent = directory.resolve(".claude/worktrees").apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(agent.resolve("checkout").toPath(), external.toPath())
        java.nio.file.Files.createSymbolicLink(directory.resolve("linkedCheckout").toPath(), external.toPath())
        fun run() = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("exportBuildModel", "--configuration-cache").build()
        run()
        val model = BuildModelReader.read(directory)
        assertEquals(setOf("settings.gradle.kts", "build.gradle.kts"), model.declarations.filter { it.kind == DeclarationInputKind.File }.map { it.path }.toSet())
        assertContains(run().output, "Reusing configuration cache")
    }

    @Test fun `export records owned output producers without running foreign compiler dependencies`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"fixture\"; enableFeaturePreview(\"TYPESAFE_PROJECT_ACCESSORS\"); include(\":client\", \"library\")")
        listOf("client", "library").forEach { name ->
            directory.resolve(name).mkdir()
            directory.resolve("$name/build.gradle.kts").writeText("plugins { java }")
        }
        directory.resolve("client/build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.model.*
            plugins { java; id("dev.shibasis.dependeasy.pipeline") }
            dependencies { implementation(project(":library")) }
            val collected = layout.buildDirectory.file("classpath.txt")
            val collector = tasks.register("collectClasspath") {
                inputs.files(configurations.named(JavaPlugin.COMPILE_CLASSPATH_CONFIGURATION_NAME))
                outputs.file(collected)
            }
            publishOutput(OutputKind.VerificationResults, collected, Verification.TypeScript, producer = collector)
        """.trimIndent())
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.model.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy.workspace { val compilerChecks by verify { include(verification(projects.client, Verification.TypeScript)) } }
        """.trimIndent())
        fun run() = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("exportBuildModel", "--parallel", "--configuration-cache", "--stacktrace").build()
        val first = run()
        assertNull(first.task(":client:compileJava"))
        assertNull(first.task(":library:compileJava"))
        assertNull(first.task(":client:collectClasspath"))
        val model = BuildModelReader.read(directory)
        val output = model.nodes.single { it.id == NodeId("fixture", ":client", "outputVerificationResultsTypeScript") }
        assertEquals(listOf(":client:collectClasspath"), (output.invocation as Invocation.Gradle).tasks)
        assertTrue(model.edges.any { it is Edge.Consumes && it.to == output.id })
        assertTrue(model.omissions.none { it.reason == "foreign task path" })
        assertContains(run().output, "Reusing configuration cache")
    }

    @Test fun `export is deterministic source validated and separate from execution`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"fixture\"")
        directory.resolve("containment.sh").writeText("exit 99\n")
        directory.resolve("package.json").writeText("""{"name":"fixture","private":true,"scripts":{"check":"exit 99"}}""")
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            val producer = tasks.register("producer") { doLast { error("Export must not execute the producer") } }
            dependeasy.workspace {
                val checks by verify { include(node(producer)) }
                val desktop by artifacts(run = dev.shibasis.dependeasy.model.Run.onLocal()) { include(checks) }
                val containment by external(dev.shibasis.dependeasy.model.ExternalCall.BashScript("containment.sh"), removal = "fixture kernel")
                val browser by external(dev.shibasis.dependeasy.model.ExternalCall.Package(dev.shibasis.dependeasy.model.PackageScript("check")), removal = "fixture kernel")
                val archive by external(dev.shibasis.dependeasy.model.ExternalCall.Fastlane(dev.shibasis.dependeasy.model.IosLane.BuildRelease), removal = "fixture kernel")
            }
        """.trimIndent())
        fun run() = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("exportBuildModel", "--configuration-cache", "--stacktrace").build()
        val legacy = listOf("build-graph.json", "build-layout.json").map { directory.resolve("build/dependeasy/$it") }
        fun oldExports() = legacy.forEach { it.parentFile.mkdirs(); it.writeText("""{"schema":1}""") }
        oldExports()
        val unrelated = directory.resolve("build/dependeasy/other.json").apply { writeText("keep") }
        val first = run()
        assertNull(first.task(":producer"))
        listOf("containment", "browser", "archive").forEach { assertNull(first.task(":${it}Command")) }
        assertTrue(legacy.none { it.exists() })
        assertEquals("keep", unrelated.readText())
        val text = directory.resolve(BuildModelReader.RelativePath).readText()
        val model = BuildModelReader.read(directory)
        listOf("containment", "browser", "archive").forEach { name ->
            assertEquals(NodeKind.External, model.nodes.single { it.id.name == name }.kind)
            assertIs<KernelSpec.ExternalCommand>(model.nodes.single { it.id.name == "${name}Command" }.kernel?.spec)
        }
        val check = model.nodes.single { it.id.name == "checks" }
        assertEquals(Effect.Verify, check.effect)
        assertEquals(5, check.declaredAt?.line)
        assertEquals("build.gradle.kts", check.declaredAt?.file)
        assertEquals("dev.shibasis.dependeasy.model.workspace.VerificationKernel", check.kernel?.className)
        assertEquals(ExecutionHost.Local, model.nodes.single { it.id.name == "desktop" }.host.execution)
        assertEquals(listOf(":checks"), (check.invocation as Invocation.Gradle).tasks)
        assertContains(run().output, "Reusing configuration cache")
        assertEquals(text, directory.resolve(BuildModelReader.RelativePath).readText())
        oldExports()
        assertContains(run().output, "Reusing configuration cache")
        assertTrue(legacy.none { it.exists() })
        assertEquals(text, directory.resolve(BuildModelReader.RelativePath).readText())
        directory.resolve("build.gradle.kts").appendText("\n")
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(directory) }
    }

    @Test fun `build model exports are local to each checkout`() {
        val included = BuildModelReader.encode(BuildModel(producer = Producer(version = "1"),
            builds = listOf(BuildIdentity("dependency", "."), BuildIdentity("nested", "alias"))))
        fun checkout(name: String, layout: String) = directory.resolve(name).apply {
            resolve("dependency/$layout").mkdirs()
            Files.createSymbolicLink(resolve("dependency/alias").toPath(), Path.of(layout))
            resolve("included.json").writeText(included)
            resolve("settings.gradle.kts").writeText("""
                rootProject.name = "fixture"
                buildCache { local { directory = file("../shared-cache") } }
            """.trimIndent())
            resolve("build.gradle.kts").writeText("""
                import dev.shibasis.dependeasy.workspace.ExportBuildModelTask
                plugins { id("dev.shibasis.dependeasy.pipeline") apply false }
                tasks.register<ExportBuildModelTask>("exportBuildModel") {
                    buildName.set("fixture")
                    version.set("1")
                    directories.set(mapOf("fixture" to ".", "dependency" to "dependency"))
                    workspaceDirectory.set(layout.projectDirectory)
                    declarationFiles.from("settings.gradle.kts", "build.gradle.kts")
                    includedModels.from("included.json")
                    outputFile.set(layout.buildDirectory.file("dependeasy/model.json"))
                    remoteHostsFile.set(layout.buildDirectory.file("dependeasy/remote/hosts.json"))
                }
            """.trimIndent())
        }
        fun export(checkout: File) = gradleRunner().withProjectDir(checkout).withPluginClasspath()
            .withArguments("exportBuildModel", "--build-cache", "--configuration-cache", "--max-workers=2").build()
            .task(":exportBuildModel")?.outcome

        val first = checkout("first", "first-layout")
        val second = checkout("second", "second-layout")
        assertEquals(TaskOutcome.SUCCESS, export(first))
        assertEquals("dependency/first-layout", BuildModelReader.read(first).builds.single { it.name == "nested" }.directory)
        assertEquals(TaskOutcome.SUCCESS, export(second))
        assertEquals("dependency/second-layout", BuildModelReader.read(second).builds.single { it.name == "nested" }.directory)
        val routing = second.resolve("build/dependeasy/remote/hosts.json")
        assertContains(routing.readText(), "dependency/second-layout")
        assertEquals(TaskOutcome.UP_TO_DATE, export(second))
    }

    @Test fun `declaration sites match under different project directory spellings`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"fixture\"")
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy.workspace { val checks by verify() }
        """.trimIndent())
        val nested = directory.resolve("nested").apply { mkdir() }
        fun export(projectDirectory: File): Map<NodeId, SourceSite?> {
            val run = gradleRunner().withProjectDir(projectDirectory).withPluginClasspath()
                .withArguments("exportBuildModel", "--no-configuration-cache", "--no-build-cache", "--rerun-tasks", "--max-workers=2").build()
            assertEquals(TaskOutcome.SUCCESS, run.task(":exportBuildModel")?.outcome)
            return BuildModelReader.read(directory).nodes.associate { it.id to it.declaredAt }
        }
        val sites = export(directory)
        val checks = assertNotNull(sites[NodeId("fixture", ":", "checks")])
        assertEquals("build.gradle.kts", checks.file)
        assertEquals(3, checks.line)
        assertEquals(sites, export(nested.resolve("..")))
    }

    @Test fun `declaration script matching resolves both loader aliases and declared script aliases`() {
        val project = directory.canonicalFile.resolve("project").apply { mkdir() }
        project.resolve("nested").mkdir()
        val script = project.resolve("build.gradle.kts").apply { createNewFile() }
        val alias = directory.canonicalFile.resolve("alias")
        Files.createSymbolicLink(alias.toPath(), Path.of("project"))
        fun loader(file: File) = "root:kotlin-dsl:${file.absolutePath}:Project/TopLevel/stage2(local)"

        assertEquals(script, declarationScript(loader(project.resolve("nested/../build.gradle.kts")), listOf(script)))
        assertEquals(script, declarationScript(loader(alias.resolve("build.gradle.kts")), listOf(script)))
        assertEquals(script, declarationScript(loader(script), listOf(alias.resolve("build.gradle.kts"))))
        assertNull(declarationScript(loader(directory.resolve("unowned/build.gradle.kts")), listOf(script)))
    }

    @Test fun `included models preserve build ownership without a second task scheduler`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"fixture\"; includeBuild(\"library\"); includeBuild(\"bootstrap\")")
        val library = directory.resolve("library").apply { mkdir() }
        library.resolve("settings.gradle.kts").writeText("rootProject.name = \"library\"")
        library.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.model.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            group = "fixture"
            val compile = tasks.register("compile") { doLast { error("Export cannot execute compilation") } }
            dependeasy.workspace { val checks by verify(role = Workspace.Verify) { include(node(compile)) } }
        """.trimIndent())
        val metadata = java.util.Properties().apply {
            BuildWorkspaceTest::class.java.classLoader.getResourceAsStream("plugin-under-test-metadata.properties")!!.use(::load)
        }
        val bootstrapJar = File("buildSrc/build/libs/dependeasy-bootstrap.jar").canonicalFile
        assertTrue(bootstrapJar.isFile)
        val files = (metadata.getProperty("implementation-classpath").split(File.pathSeparator) + bootstrapJar.path)
            .joinToString(",") { BuildModelReader.json.encodeToString(kotlinx.serialization.serializer<String>(), it) }
        val bootstrap = directory.resolve("bootstrap").apply { mkdir() }
        bootstrap.resolve("settings.gradle.kts").writeText("rootProject.name = \"bootstrap\"")
        bootstrap.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.bootstrap.publishPluginVerificationModel
            buildscript { dependencies { classpath(files($files)) } }
            group = "fixture"
            val result = layout.buildDirectory.file("dependeasy/plugin-tests.txt")
            val tests = tasks.register("test") {
                outputs.file(result)
                doLast { error("Export cannot execute bootstrap tests") }
            }
            configurations.create("pluginVerification") {
                isCanBeConsumed = true
                isCanBeResolved = false
                attributes.attribute(Attribute.of("dependeasy.output", String::class.java), "VerificationResults:Plugin")
                outgoing.artifact(result) { builtBy(tests) }
            }
            publishPluginVerificationModel(tests, result, files($files))
        """.trimIndent())
        val implementation = bootstrap.resolve("model/src/main/kotlin/Kernel.kt").apply {
            parentFile.mkdirs(); writeText("class Kernel")
        }
        val contract = bootstrap.resolve("toolchain/src/contracts/kotlin/Contract.kt").apply {
            parentFile.mkdirs(); writeText("class Contract")
        }
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.model.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy.workspace {
                val library = BuildHandle("library", "fixture")
                val framework = include(library)
                val checks by verify { include(framework.verify) }
                val tooling = BuildHandle("bootstrap", "fixture")
                include(tooling)
                val plugin by verify { include(verification(tooling, Verification.Plugin)) }
            }
        """.trimIndent())
        fun run() = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("exportBuildModel", "--configuration-cache", "--stacktrace").build()
        val first = run()
        assertNull(first.task(":library:compile"))
        assertNull(first.task(":bootstrap:test"))
        val model = BuildModelReader.read(directory)
        assertEquals(setOf("fixture", "library", "bootstrap"), model.builds.map { it.name }.toSet())
        assertContains(model.nodes.map { it.id }, NodeId("library", ":", "compile"))
        assertTrue(model.edges.any { it.to == NodeId("library", ":", "outputWorkspaceCompletionVerify") })
        val producer = model.nodes.single { it.id == NodeId("bootstrap", ":", "outputVerificationResultsPlugin") }
        assertEquals(listOf(":test"), (producer.invocation as Invocation.Gradle).tasks)
        assertEquals("org.gradle.api.DefaultTask", producer.kernel?.className)
        assertEquals("build.gradle.kts", producer.declaredAt?.file)
        assertEquals(15, producer.declaredAt?.line)
        assertTrue(model.edges.any { it.from == producer.id && it.to == NodeId("bootstrap", ":", "test") })
        assertEquals(setOf("fixture", "library").map {
            Omission(NodeId(it, ":", "outputDeclaredBuildModel"), "Output is declared by its owning plugin")
        }.toSet(), model.omissions.toSet())
        assertFalse(bootstrap.resolve("build/dependeasy/plugin-tests.txt").exists())
        assertContains(run().output, "Reusing configuration cache")
        assertEquals(model, BuildModelReader.read(directory))
        implementation.appendText("\n")
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(directory) }
        assertNull(run().task(":bootstrap:test"))
        contract.delete()
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(directory) }
        run()
        contract.writeText("class Contract")
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(directory) }
        run()
        assertContains(run().output, "Reusing configuration cache")
        BuildModelReader.read(directory)
    }

    @Test fun `file declarations survive configuration cache without becoming resolved inputs`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"fixture\"")
        directory.resolve("source.txt").writeText("source")
        directory.resolve("sources").mkdir()
        directory.resolve("sources/entry.ts").writeText("export const value = 1")
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.process.ProcessTask
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            val compiler = tasks.register<ProcessTask>("compiler") {
                workingDirectory.set(layout.projectDirectory)
                executable.set("/bin/sh"); toolVersion.set("fixture")
                arguments.set(listOf("-c", "mkdir -p build; printf compiled > build/compiled.txt"))
                sourceFiles.from(files(file("source.txt")), fileTree("sources") { include("**/*.ts") })
                outputFiles.from(layout.buildDirectory.file("compiled.txt"))
            }
            dependeasy.workspace { val checks by verify { include(node(compiler)) } }
        """.trimIndent())
        fun run(cache: Boolean = true, compile: Boolean = false) = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments(*(if (compile) arrayOf("compiler", "exportBuildModel") else arrayOf("exportBuildModel")), if (cache) "--configuration-cache" else "--no-configuration-cache", "--rerun-tasks", "--stacktrace").build()
        assertNull(run(false).task(":compiler"))
        val model = directory.resolve(BuildModelReader.RelativePath).readText()
        assertNull(run().task(":compiler"))
        assertEquals(model, directory.resolve(BuildModelReader.RelativePath).readText())
        val repeated = run()
        assertNull(repeated.task(":compiler"))
        assertContains(repeated.output, "Reusing configuration cache")
        assertEquals(model, directory.resolve(BuildModelReader.RelativePath).readText())
        assertNotNull(run(compile = true).task(":compiler"))
        assertEquals(model, directory.resolve(BuildModelReader.RelativePath).readText())
    }
}
