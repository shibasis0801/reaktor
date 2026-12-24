package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.specs.BuildDeclarationInputs
import dev.shibasis.dependeasy.model.testing.VerificationEffect
import dev.shibasis.dependeasy.model.testing.VerificationTarget
import dev.shibasis.dependeasy.model.workspace.GradlePlan
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import dev.shibasis.dependeasy.model.workspace.PlannedGradleTask
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class BuildModelReaderTest {
    @TempDir lateinit var root: File
    private val node = Node(NodeId("fixture", ":", "checks"), NodeKind.Target, "checks", Effect.Verify,
        HostRequirement(), SourceSite("fixture", "build.gradle.kts", 3), KernelRef("FixtureTask"), Invocation.Gradle(listOf(":checks")))
    private fun model() = BuildModel(producer = Producer(version = "fixture"), builds = listOf(BuildIdentity("fixture", ".")), nodes = listOf(node))

    @Test fun `verification aggregates keep the common environment and strongest reviewed effect`() {
        val dev = Environment("dev")
        val read = node.copy(id = node.id.copy(name = "read"), verificationTarget = VerificationTarget(dev, VerificationEffect.LiveRead))
        val write = node.copy(id = node.id.copy(name = "write"), verificationTarget = VerificationTarget(dev, VerificationEffect.NonProductionWrite))
        val production = read.copy(id = node.id.copy(name = "production"),
            verificationTarget = VerificationTarget(Environment("production"), VerificationEffect.LiveRead))
        val empty = FileSet(emptyList())
        val spec = KernelSpec.BuildModelExport("fixture", "fixture", mapOf("fixture" to "."), empty, empty, empty, empty)
        val dependencies = listOf(Edge.Includes(node.id, read.id), Edge.After(node.id, write.id))
        fun export(edges: List<Edge>) = BuildModelKernel.build(spec, root, listOf(node, read, write, production), edges,
            emptyList(), emptyList(), emptyList(), emptyList())
        val aggregate = export(dependencies + Edge.OrderedAfter(node.id, production.id)).nodes.single { it.id == node.id }
        assertEquals(listOf(dev), aggregate.environments)
        assertEquals(write.verificationTarget, aggregate.verificationTarget)
        assertContains(assertFailsWith<IllegalArgumentException> {
            export(dependencies + Edge.Includes(node.id, production.id))
        }.message.orEmpty(), "${node.id} has verification dependencies with no common environment")
    }

    @Test fun `relations exact task plans and recorded receipts preserve the same node identities`() {
        val app = node.copy(id = NodeId("fixture", ":app", "outputVerificationResultsJvm"),
            invocation = Invocation.Gradle(listOf(":app:jvmTest")), host = HostRequirement(execution = ExecutionHost.Local))
        val options = listOf(
            OptionValue("fixture.enabled", OptionType.Boolean, "true", OptionSource.LocalProperties, "local.properties",
                scope = ":", defaultValue = "false", resolutionOrder = BuildOption.boolean("fixture.enabled").resolutionOrder),
            OptionValue("fixture.count", OptionType.Integer, "2", OptionSource.Default, scope = ":app", defaultValue = "2",
                resolutionOrder = BuildOption.integer("fixture.count", 2).resolutionOrder),
            OptionValue("fixture.unrelated", OptionType.String, "other", OptionSource.Default, scope = ":other"))
            .map { option -> DeclarationInput("fixture", "option:${option.scope}:${option.name}", BuildModelReader.digest(option.toString()), DeclarationInputKind.Option, option) }
        val declared = model().copy(nodes = listOf(node, app), edges = listOf(Edge.Consumes(node.id, app.id, "VerificationResults:Jvm")),
            declarations = options)
        assertEquals(setOf("fixture.enabled", "fixture.count"), declared.buildOptions(node.id).map { it.option!!.name }.toSet())
        assertEquals(listOf("fixture.enabled"), declared.copy(edges = emptyList()).buildOptions(node.id).map { it.option!!.name })
        assertEquals(listOf("fixture.enabled"), declared.copy(edges = listOf(Edge.OrderedAfter(node.id, app.id))).buildOptions(node.id).map { it.option!!.name })
        val file = root.resolve(BuildModelReader.RelativePath).apply { parentFile.mkdirs(); writeText(BuildModelReader.encode(declared)) }
        val explanation = BuildModelReader.explain(root, node.id.toString(), limit = 1)
        assertEquals(2, explanation.getValue("totalOptions").jsonPrimitive.int)
        assertEquals(1, explanation.getValue("nextOffset").jsonPrimitive.int)
        val effective = explanation.getValue("options").jsonArray.single().jsonObject
        assertEquals("false", effective.getValue("defaultValue").jsonPrimitive.content)
        assertEquals("LocalProperties", effective.getValue("source").jsonPrimitive.content)
        assertEquals("fixture.count", BuildModelReader.explain(root, node.id.toString(), offset = 1, limit = 1)
            .getValue("options").jsonArray.single().jsonObject.getValue("name").jsonPrimitive.content)
        val details = BuildModelReader.nodeDetails(root, node.id.toString())
        assertEquals(app.id, BuildModelReader.json.decodeFromJsonElement<Edge>(details.getValue("edges").jsonArray.single()).to)
        assertEquals(ExecutionHost.Local, BuildModelReader.json.decodeFromJsonElement<HostRequirement>(details.getValue("effectiveHost")).execution)
        val page = BuildModelReader.modelPage(root, limit = 1)
        assertEquals(1, page.getValue("nextOffset").jsonPrimitive.int)
        assertEquals(2, page.getValue("total").jsonPrimitive.int)
        assertEquals(app.id, BuildModelReader.json.decodeFromJsonElement<NodeId>(BuildModelReader.modelPage(root, offset = 1, limit = 1)
            .getValue("nodes").jsonArray.single().jsonObject.getValue("id")))
        assertEquals(1, BuildModelReader.modelPage(root, "edges", limit = 1).getValue("total").jsonPrimitive.int)
        assertTrue(BuildModelReader.modelPage(root, "edges", offset = 1).getValue("edges").jsonArray.isEmpty())
        val beyond = BuildModelReader.modelPage(root, offset = Int.MAX_VALUE)
        assertTrue(beyond.getValue("nodes").jsonArray.isEmpty())
        assertFalse(beyond.containsKey("nextOffset"))
        val tree = BuildModelReader.tree(root, node.id.toString())
        val treeRoot = tree.getValue("roots").jsonArray.single().jsonObject
        assertEquals(node.id.toString(), treeRoot.getValue("id").jsonPrimitive.content)
        val related = treeRoot.getValue("children").jsonArray.single().jsonObject
        assertEquals(app.id.toString(), related.getValue("node").jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals("source", tree.getValue("truth").jsonPrimitive.content)
        val unrunStory = BuildModelReader.story(root, node.id.toString())
        assertEquals(treeRoot.getValue("id"), unrunStory.getValue("roots").jsonArray.single().jsonObject.getValue("id"))
        assertContains(unrunStory.getValue("markdown").jsonPrimitive.content, "Last run: unavailable")
        assertContains(BuildModelReader.story(root, node.id.toString(), depth = 0).getValue("markdown").jsonPrimitive.content, "1 unexpanded relationships")
        assertEquals(1, BuildModelReader.kernels(root, limit = 1).getValue("total").jsonPrimitive.int)
        assertEquals(2, BuildModelReader.kernels(root).getValue("kernels").jsonArray.single().jsonObject.getValue("missingSpecs").jsonPrimitive.int)
        val cycleModel = declared.copy(edges = declared.edges + Edge.After(app.id, node.id))
        file.writeText(BuildModelReader.encode(cycleModel))
        val cyclic = BuildModelReader.tree(root, node.id.toString(), depth = 8)
        assertTrue(cyclic.toString().contains("\"cycle\":true"))
        assertContains(BuildModelReader.story(root, node.id.toString()).getValue("markdown").jsonPrimitive.content, "Cycle: already shown above")
        assertFailsWith<IllegalArgumentException> { BuildModelReader.tree(root, depth = 9) }
        assertFailsWith<IllegalArgumentException> { BuildModelReader.tree(root, "missing") }
        file.writeText(BuildModelReader.encode(declared))
        val tasks = (0..24).map { index -> PlannedGradleTask(NodeId("fixture", ":app", "task$index"),
            if (index == 0) emptyList() else listOf(NodeId("fixture", ":app", "task${index - 1}"))) }
        val plan = GradlePlan(node = app.id, modelDigest = BuildModelReader.digest(file), requestDigest = "request",
            contextDigest = "context", invocation = listOf(":app:jvmTest"), configuredMillis = 321, tasks = tasks)
        root.resolve(GradleProtocol.PlanDirectory + "/plan.json").apply { parentFile.mkdirs(); writeText(BuildModelReader.json.encodeToString(plan)) }
        val invalid = plan.copy(tasks = listOf(tasks.last()))
        root.resolve(GradleProtocol.PlanDirectory + "/stale.json").writeText(BuildModelReader.json.encodeToString(invalid.copy(modelDigest = "outdated")))
        root.resolve(GradleProtocol.PlanDirectory + "/legacy.json").writeText("""{"schemaVersion":1,"id":"web"}""")
        assertEquals(plan, BuildModelReader.retainedPlan(root, app.id.toString()))
        assertEquals(25, BuildModelReader.tree(root, app.id.toString(), expand = true).getValue("roots").jsonArray.single().jsonObject.getValue("gradlePlan").jsonObject.getValue("totalTasks").jsonPrimitive.int)
        assertEquals(10, BuildModelReader.planPage(plan).getValue("nextOffset").jsonPrimitive.int)
        val receipt = RunReceipt(run = "observed", build = "fixture", requestedNodes = listOf(node.id), requestedTasks = listOf(":checks"),
            startedAtEpochMillis = 1, finishedAtEpochMillis = 2, status = ReceiptStatus.Failed,
            tasks = listOf(TaskObservation(NodeId("fixture", ":app", "jvmTest"), TaskOutcome.Failed, 1, 1)),
            modelDigest = null, modelOmission = "No source identity available", resolvedOptions = declared.buildOptions(node.id))
        root.resolve(GradleProtocol.ReceiptDirectory + "/observed.json").apply { parentFile.mkdirs(); writeText(BuildModelReader.json.encodeToString(receipt)) }
        val observed = BuildModelReader.receiptPage(root, app.id.toString())
        assertEquals("recorded", observed.getValue("truth").jsonPrimitive.content)
        assertFalse(observed.getValue("matchesCurrentModel").jsonPrimitive.boolean)
        assertEquals(receipt.modelOmission, observed.getValue("receipt").jsonObject.getValue("modelOmission").jsonPrimitive.content)
        val receiptPage = BuildModelReader.receiptPage(root, app.id.toString(), limit = 1).getValue("receipt").jsonObject
        assertEquals(2, receiptPage.getValue("totalOptions").jsonPrimitive.int)
        assertEquals(1, receiptPage.getValue("nextOffset").jsonPrimitive.int)
        assertEquals("LocalProperties", receiptPage.getValue("resolvedOptions").jsonArray.single().jsonObject
            .getValue("option").jsonObject.getValue("source").jsonPrimitive.content)
        assertEquals("observed", BuildModelReader.receiptPage(root, node.id.toString()).getValue("receipt").jsonObject.getValue("run").jsonPrimitive.content)
        val story = BuildModelReader.story(root, node.id.toString())
        val storyRoot = story.getValue("roots").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("observed"), storyRoot.getValue("lastReceipt").jsonObject["run"])
        assertEquals(JsonPrimitive(false), storyRoot.getValue("lastReceipt").jsonObject["matchesCurrentModel"])
        assertEquals(JsonPrimitive("observed"), storyRoot.getValue("children").jsonArray.single().jsonObject.getValue("node").jsonObject.getValue("lastReceipt").jsonObject["run"])
        assertContains(story.getValue("markdown").jsonPrimitive.content, "Failed (recorded; matches current model: false; dry run: false)")
        root.resolve(GradleProtocol.ReceiptDirectory + "/current.json").writeText(BuildModelReader.json.encodeToString(receipt.copy(
            run = "current", finishedAtEpochMillis = 3, status = ReceiptStatus.Succeeded, dryRun = true, modelDigest = BuildModelReader.digest(file))))
        assertContains(BuildModelReader.story(root, node.id.toString()).getValue("markdown").jsonPrimitive.content,
            "Succeeded (recorded; matches current model: true; dry run: true)")
        root.resolve(GradleProtocol.ReceiptDirectory + "/later-file-older-run.json").writeText(BuildModelReader.json.encodeToString(receipt))
        val latest = BuildModelReader.story(root, node.id.toString()).getValue("roots").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("current"), latest.getValue("lastReceipt").jsonObject["run"])
        assertEquals(JsonPrimitive("current"), latest.getValue("children").jsonArray.single().jsonObject.getValue("node").jsonObject.getValue("lastReceipt").jsonObject["run"])
        root.resolve(GradleProtocol.ReceiptDirectory + "/unrelated.json").writeText(BuildModelReader.json.encodeToString(receipt.copy(
            run = "unrelated", requestedNodes = emptyList(), tasks = emptyList(), finishedAtEpochMillis = 4)))
        assertEquals(latest, BuildModelReader.story(root, node.id.toString()).getValue("roots").jsonArray.single().jsonObject)
        repeat(25) { index -> root.resolve(GradleProtocol.ReceiptDirectory + "/history-$index.json").writeText(
            BuildModelReader.json.encodeToString(receipt.copy(run = "history-$index", finishedAtEpochMillis = 5L + index))) }
        val history = BuildModelReader.receiptPage(root, node.id.toString())
        assertEquals(JsonPrimitive(28), history["totalRuns"])
        assertEquals((24 downTo 5).map { "history-$it" }, history.getValue("runs").jsonArray.map { it.jsonObject.getValue("run").jsonPrimitive.content })
        assertEquals(JsonPrimitive("history-24"), history.getValue("receipt").jsonObject["run"])
        assertEquals(JsonPrimitive(28), BuildModelReader.receiptPage(root, app.id.toString())["totalRuns"])
        val older = BuildModelReader.receiptPage(root, node.id.toString(), "observed", offset = 1, limit = 1).getValue("receipt").jsonObject
        assertEquals(JsonPrimitive("observed"), older["run"])
        assertEquals(1, older.getValue("resolvedOptions").jsonArray.size)
        assertTrue(older.getValue("tasks").jsonArray.isEmpty())
        val damaged = root.resolve(GradleProtocol.ReceiptDirectory + "/damaged.json").apply { writeText("{}") }
        assertFailsWith<IllegalArgumentException> { BuildModelReader.receiptPage(root, node.id.toString()) }
        damaged.delete()
        val roots = (0..10).map { node.copy(id = node.id.copy(name = "root$it")) }
        file.writeText(BuildModelReader.encode(declared.copy(nodes = roots, edges = emptyList())))
        val firstStory = BuildModelReader.story(root)
        assertEquals(10, firstStory.getValue("roots").jsonArray.size)
        assertEquals(JsonPrimitive(10), firstStory["nextOffset"])
        assertContains(firstStory.getValue("markdown").jsonPrimitive.content, "More roots: continue at offset 10")
        val lastStory = BuildModelReader.story(root, offset = 10)
        assertEquals(roots.last().id.toString(), lastStory.getValue("roots").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content)
        assertFalse("nextOffset" in lastStory)
        assertContains(BuildModelReader.story(root, offset = 11).getValue("markdown").jsonPrimitive.content, "No roots on this page")
        val source = root.resolve("build.gradle.kts").apply { writeText("original") }
        val sourceModel = declared.copy(declarations = listOf(DeclarationInput("fixture", "build.gradle.kts", BuildModelReader.digest(source))))
        file.writeText(BuildModelReader.encode(sourceModel))
        source.writeText("changed")
        assertContains(BuildModelReader.story(root, node.id.toString()).getValue("markdown").jsonPrimitive.content, "Declarations: stale")
        file.writeText(BuildModelReader.encode(declared.copy(omissions = listOf(Omission(app.id, "Changed declaration coverage")))))
        assertNull(BuildModelReader.retainedPlan(root, app.id.toString()))
        assertEquals("unavailable", BuildModelReader.receiptPage(root, app.id.toString(), "absent").getValue("truth").jsonPrimitive.content)
        assertFailsWith<IllegalArgumentException> { BuildModelReader.modelPage(root, limit = 0) }
        assertFailsWith<IllegalArgumentException> { BuildModelReader.planPage(plan, offset = -1) }
        file.writeText(BuildModelReader.encode(declared))
        root.resolve(GradleProtocol.PlanDirectory + "/plan.json").writeText(BuildModelReader.json.encodeToString(invalid))
        assertFailsWith<IllegalArgumentException> { BuildModelReader.retainedPlan(root, app.id.toString()) }
    }

    @Test fun `deployment receipt batches preserve build environment service and stale-source boundaries`() {
        val declaration = root.resolve("build.gradle.kts").apply { writeText("plugins {}") }
        val deploy = node.copy(effect = Effect.Deploy)
        val included = deploy.copy(id = NodeId("included", ":", "deploy"))
        val declared = model().copy(builds = listOf(BuildIdentity("fixture", "."), BuildIdentity("included", "included")),
            nodes = listOf(node.copy(id = node.id.copy(name = "verify")), deploy, included),
            declarations = listOf(DeclarationInput("fixture", "build.gradle.kts", BuildModelReader.digest(declaration))))
        root.resolve(BuildModelReader.RelativePath).apply { parentFile.mkdirs(); writeText(BuildModelReader.encode(declared)) }
        val first = DeployReceipt(deploy.id, Environment("dev"), ServiceRef("first"), "first-run", "apply",
            "fixture", "fixture", "plan", "artifact", "version", null, ReceiptStatus.Succeeded, "verify", 1, 2)
        val second = first.copy(node = included.id, service = ServiceRef("second"), run = "included-run")
        fun write(owner: File, receipt: DeployReceipt, file: String = receipt.run) {
            owner.resolve("${GradleProtocol.ReceiptDirectory}/deploy/$file.json").apply {
                parentFile.mkdirs(); writeText(BuildModelReader.json.encodeToString(receipt))
            }
        }
        write(root, first)
        write(root.resolve("included"), second)
        write(root, first.copy(run = "older", finishedAtEpochMillis = 1))
        write(root, first.copy(run = "other-service", service = ServiceRef("other"), finishedAtEpochMillis = 20))
        repeat(12) { index -> write(root, first.copy(run = "prod-$index", environment = Environment("prod"), finishedAtEpochMillis = 30L + index)) }
        val ids = listOf(deploy.id.toString(), included.id.toString())
        fun receipts(result: JsonObject, id: NodeId) = result.getValue("receipts").jsonObject.getValue(id.toString()).jsonArray
            .map { BuildModelReader.json.decodeFromJsonElement<DeployReceipt>(it) }
        val result = BuildModelReader.deploymentReceipts(root, ids, "dev")
        assertEquals("source", result.getValue("declarationTruth").jsonPrimitive.content)
        assertEquals(listOf(first, first.copy(run = "other-service", service = ServiceRef("other"), finishedAtEpochMillis = 20)),
            receipts(result, deploy.id))
        assertEquals(listOf(second), receipts(result, included.id))
        assertEquals("prod-11", receipts(BuildModelReader.deploymentReceipts(root, ids, "prod"), deploy.id).single().run)
        assertTrue(receipts(BuildModelReader.deploymentReceipts(root, ids, "prod"), included.id).isEmpty())
        declaration.writeText("changed")
        val stale = BuildModelReader.deploymentReceipts(root, ids, "dev")
        assertEquals("recorded", stale.getValue("truth").jsonPrimitive.content)
        assertTrue(stale.getValue("stale").jsonPrimitive.boolean)
        assertEquals(1, stale.getValue("changedDeclarationCount").jsonPrimitive.int)
        assertEquals(receipts(result, included.id), receipts(stale, included.id))
        for (invalid in listOf(emptyList(), ids + ids.first(), List(65) { "fixture:deploy$it" }, listOf("fixture:missing"),
            listOf("fixture:verify"))) assertFailsWith<IllegalArgumentException> {
            BuildModelReader.deploymentReceipts(root, invalid, "dev")
        }
        assertFailsWith<IllegalArgumentException> { BuildModelReader.deploymentReceipts(root, ids, "") }
        write(root, first.copy(artifactDigest = "x".repeat(192 * 1024)))
        assertFailsWith<IllegalArgumentException> { BuildModelReader.deploymentReceipts(root, ids, "dev") }
    }

    @Test fun `large input collections remain reachable through bounded node pages`() {
        val inputs = (0..116).map { index -> FileInput(FileInputKind.Tree, "source$index", (0..21).map { "include$it" }) }
        val declared = node.copy(inputs = listOf(FileSet(emptyList(), declarations = inputs)))
        root.resolve(BuildModelReader.RelativePath).apply { parentFile.mkdirs(); writeText(BuildModelReader.encode(model().copy(nodes = listOf(declared)))) }
        val details = BuildModelReader.nodeDetails(root, node.id.toString())
        val path = "/node/inputs/0/declarations"
        assertTrue(details.getValue("collections").jsonArray.any { it.jsonObject["path"]?.jsonPrimitive?.content == path })
        val all = mutableListOf<JsonElement>()
        var offset = 0
        do {
            val page = BuildModelReader.nodeDetails(root, node.id.toString(), path, offset)
            all.addAll(page.getValue("items").jsonArray)
            offset = page["nextOffset"]?.jsonPrimitive?.int ?: -1
        } while (offset >= 0)
        assertEquals(inputs.map { it.identity }, all.map { it.jsonObject.getValue("identity").jsonPrimitive.content })
        val nested = BuildModelReader.nodeDetails(root, node.id.toString(), "$path/116/includes", 10)
        assertEquals((10..19).map { "include$it" }, nested.getValue("items").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(20, nested.getValue("nextOffset").jsonPrimitive.int)
        assertFailsWith<IllegalArgumentException> { BuildModelReader.nodeDetails(root, node.id.toString(), offset = 10) }
    }

    @Test fun `schema size and duplicate identities fail closed`() {
        val obsolete = BuildModelReader.json.parseToJsonElement(BuildModelReader.encode(model().copy(schema = 2))).jsonObject
        val failure = assertFailsWith<IllegalArgumentException> {
            BuildModelReader.decode(JsonObject(obsolete + ("nodes" to JsonArray(listOf(buildJsonObject { put("worker", "legacy") })))).toString())
        }
        assertTrue(failure.message.orEmpty().contains("exportBuildModel"))
        assertFailsWith<IllegalArgumentException> { BuildModelReader.decode(" ".repeat(BuildModelReader.MaxBytes + 1)) }
        assertFailsWith<IllegalArgumentException> { BuildModelReader.decode(BuildModelReader.encode(model().copy(nodes = listOf(node, node)))) }
    }

    @Test fun `a composite model larger than eight MiB remains readable`() {
        val declared = model()
        val output = root.resolve(BuildModelReader.RelativePath).apply { parentFile.mkdirs() }
        val formerLimit = 8 * 1024 * 1024
        val encoded = BuildModelReader.encode(declared).padEnd(formerLimit + 1, ' ')
        output.writeText(encoded)
        assertEquals(declared, BuildModelReader.read(root))
    }

    @Test fun `staleness follows content rather than modification times`() {
        val input = root.resolve("build.gradle.kts").apply { writeText("first") }
        val output = root.resolve(BuildModelReader.RelativePath).apply { parentFile.mkdirs() }
        output.writeText(BuildModelReader.encode(model().copy(declarations = listOf(DeclarationInput("fixture", input.name, BuildModelReader.digest(input))))))
        assertEquals(node, BuildModelReader.node(root, node.id.toString()))
        val time = input.lastModified()
        input.writeText("other")
        input.setLastModified(time)
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(root) }
        val details = BuildModelReader.nodeDetails(root, node.id.toString())
        assertEquals("stale", details.getValue("truth").jsonPrimitive.content)
        assertTrue(details.getValue("stale").jsonPrimitive.boolean)
        assertEquals(listOf("fixture:build.gradle.kts"), details.getValue("changedDeclarations").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("stale", BuildModelReader.modelPage(root).getValue("truth").jsonPrimitive.content)
        assertFailsWith<IllegalArgumentException> { BuildModelReader.retainedPlan(root, node.id.toString()) }
        assertEquals("unavailable", BuildModelReader.receiptPage(root, node.id.toString()).getValue("truth").jsonPrimitive.content)
        input.writeText("first")
        input.setLastModified(time + 1000)
        assertEquals(node, BuildModelReader.node(root, node.id.toString()))
    }

    @Test fun `stale changed declarations are paged without weakening path validation`() {
        val files = (0..16).map { index -> root.resolve("input$index.gradle.kts").apply { writeText("before") } }
        val inputs = files.map { DeclarationInput("fixture", it.name, BuildModelReader.digest(it)) }
        val output = root.resolve(BuildModelReader.RelativePath).apply { parentFile.mkdirs() }
        output.writeText(BuildModelReader.encode(model().copy(declarations = inputs)))
        files.forEach { it.writeText("after") }
        val details = BuildModelReader.nodeDetails(root, node.id.toString())
        assertEquals(10, details.getValue("changedDeclarations").jsonArray.size)
        assertTrue(details.getValue("collections").jsonArray.any { it.jsonObject["path"]?.jsonPrimitive?.content == "/changedDeclarations" })
        val tail = BuildModelReader.nodeDetails(root, node.id.toString(), "/changedDeclarations", 10)
        assertEquals(7, tail.getValue("items").jsonArray.size)
        assertEquals("stale", tail.getValue("truth").jsonPrimitive.content)
        output.writeText(BuildModelReader.encode(model().copy(declarations = listOf(inputs.first().copy(path = "../outside")))))
        assertFailsWith<IllegalArgumentException> { BuildModelReader.nodeDetails(root, node.id.toString()) }
        assertFailsWith<IllegalArgumentException> { BuildModelReader.modelPage(root) }
    }


    @Test fun `affected selection follows declared files and graph consumers with honest coverage`() {
        fun git(directory: File, vararg arguments: String): String {
            val process = ProcessBuilder(listOf("git", "-C", directory.path) + arguments).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { output }
            return output.trim()
        }
        val included = root.resolve("included").apply { mkdirs() }
        for (directory in listOf(root, included)) {
            git(directory, "init")
            directory.resolve("src").mkdirs()
            directory.resolve("src/A.kt").writeText("before")
            directory.resolve(".gitignore").writeText("/build/\n/included/\nignored.kt\n/not-a-repository/\n")
            directory.resolve("build.gradle.kts").writeText("plugins {}")
            directory.resolve("src/Delete.kt").writeText("deleted")
            directory.resolve("src/Old.kt").writeText("renamed")
            git(directory, "add", ".")
            git(directory, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "-c", "core.hooksPath=/dev/null", "commit", "-m", "baseline")
        }
        val source = node.copy(id = NodeId("fixture", ":", "compile"), inputs = listOf(FileSet(emptyList(), declarations = listOf(
            FileInput(FileInputKind.Tree, "src", includes = listOf("**/*.kt"), excludes = listOf("Delete.kt")),
            FileInput(FileInputKind.Configuration, "runtimeClasspath")))))
        val dependency = source.copy(id = NodeId("included", ":", "compile"), inputs = listOf(FileSet(listOf("src/A.kt"))))
        val ordered = node.copy(id = NodeId("fixture", ":", "ordered"))
        val declaration = root.resolve("build.gradle.kts")
        val model = model().copy(builds = listOf(BuildIdentity("fixture", "."), BuildIdentity("included", "included"), BuildIdentity("unresolved", "not-a-repository")),
            declarations = listOf(DeclarationInput("fixture", declaration.name, BuildModelReader.digest(declaration))),
            nodes = listOf(node, source, dependency, ordered),
            edges = listOf(Edge.Consumes(node.id, source.id, "classes"), Edge.After(node.id, dependency.id),
                Edge.After(source.id, node.id), Edge.OrderedAfter(ordered.id, source.id)))
        root.resolve("not-a-repository").mkdirs()
        root.resolve(BuildModelReader.RelativePath).apply { parentFile.mkdirs(); writeText(BuildModelReader.encode(model)) }
        root.resolve("src/A.kt").writeText("after")
        root.resolve("src/Delete.kt").delete()
        root.resolve("src/Old.kt").renameTo(root.resolve("src/Renamed.kt"))
        root.resolve("src/New file\nname.kt").writeText("new")
        root.resolve("ignored.kt").writeText("ignored")
        root.resolve("README.md").writeText("unmatched")
        root.resolve("src2").mkdirs()
        root.resolve("src2/Decoy.kt").writeText("unmatched")
        included.resolve("src/A.kt").writeText("after")
        fun pages(view: String): List<JsonObject> {
            val result = mutableListOf<JsonObject>()
            var offset = 0
            do {
                val page = BuildModelReader.affected(root, "HEAD", view, offset, 2)
                result += page.getValue(view).jsonArray.map { it.jsonObject }
                offset = page["nextOffset"]?.jsonPrimitive?.int ?: -1
            } while (offset >= 0)
            return result
        }
        val selection = pages("nodes")
        assertEquals(setOf(node.id, source.id, dependency.id).map { it.toString() }.toSet(),
            selection.map { it.getValue("id").jsonPrimitive.content }.toSet())
        assertTrue(selection.any { it["via"]?.jsonPrimitive?.content == source.id.toString() })
        assertTrue(selection.any { it["via"]?.jsonPrimitive?.content == dependency.id.toString() })
        val changes = pages("changes")
        val paths = changes.filter { it["build"]?.jsonPrimitive?.content == "fixture" }.map { it.getValue("path").jsonPrimitive.content }
        assertTrue(paths.containsAll(listOf("src/Delete.kt", "src/Old.kt", "src/Renamed.kt", "src/New file\nname.kt")))
        assertFalse("ignored.kt" in paths)
        assertEquals(2, changes.count { !it.getValue("matched").jsonPrimitive.boolean })
        val omissions = pages("omissions").toString()
        assertContains(omissions, "Tree filters conservatively")
        assertContains(omissions, "runtimeClasspath")
        assertContains(omissions, "unresolved")
        assertEquals(2, pages("revisions").size)
        val inventory = BuildModelReader.affectedInputs(root, "HEAD")
        for (view in listOf("nodes", "changes", "omissions", "revisions"))
            assertEquals(pages(view), inventory.getValue(view).jsonArray.map { it.jsonObject })
        val observed = BuildModelReader.affected(root, "HEAD")
        assertEquals("source", observed.getValue("truth").jsonPrimitive.content)
        assertEquals("partial", observed.getValue("coverage").jsonPrimitive.content)
        assertFalse(observed.getValue("reuseAllowed").jsonPrimitive.boolean)
        for (bad in listOf("--help", "missing-reference", "HEAD\n--help")) assertFailsWith<IllegalArgumentException> {
            BuildModelReader.affected(root, bad)
        }
        declaration.writeText("changed")
        val stale = BuildModelReader.affected(root, "HEAD")
        assertEquals("stale", stale.getValue("truth").jsonPrimitive.content)
        assertEquals(4, stale.getValue("selectedNodeCount").jsonPrimitive.int)
        assertTrue(pages("nodes").any { it.getValue("reason").jsonPrimitive.content.startsWith("Build declaration changed") })
    }

    @Test fun `affected selection reads one git root above several builds`() {
        fun git(directory: File, vararg arguments: String): String {
            val process = ProcessBuilder(listOf("git", "-C", directory.path) + arguments).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { output }
            return output.trim()
        }
        val repository = root.resolve("dev").apply { mkdirs() }
        val alpha = repository.resolve("alpha")
        listOf("alpha/src/A.kt", "alpha/inner/src/I.kt", "beta/src/B.kt", "other/O.kt", "skipped/src/S.kt").forEach {
            repository.resolve(it).apply { parentFile.mkdirs(); writeText("before") }
        }
        repository.resolve(".gitignore").writeText("build/\n/skipped/\n")
        git(repository, "init")
        git(repository, "add", ".")
        git(repository, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", "-c", "core.hooksPath=/dev/null", "commit", "-m", "baseline")
        listOf("alpha/src/A.kt", "alpha/inner/src/I.kt", "beta/src/B.kt", "other/O.kt", "skipped/src/S.kt").forEach { repository.resolve(it).writeText("after") }
        repository.resolve("beta/src/New.kt").writeText("new")
        repository.resolve("other/New.kt").writeText("new")
        fun compile(build: String) = node.copy(id = NodeId(build, ":", "compile"),
            inputs = listOf(FileSet(emptyList(), declarations = listOf(FileInput(FileInputKind.Tree, "src")))))
        val builds = listOf("alpha" to ".", "inner" to "inner", "beta" to "../beta", "skipped" to "../skipped")
        val model = model().copy(builds = builds.map { (name, directory) -> BuildIdentity(name, directory) },
            nodes = builds.map { compile(it.first) })
        alpha.resolve(BuildModelReader.RelativePath).apply { parentFile.mkdirs(); writeText(BuildModelReader.encode(model)) }
        val inventory = BuildModelReader.affectedInputs(alpha, "HEAD")
        fun rows(view: String, vararg fields: String) = inventory.getValue(view).jsonArray.map { row ->
            fields.joinToString("|") { row.jsonObject.getValue(it).jsonPrimitive.content }
        }
        assertEquals(listOf("alpha|src/A.kt", "beta|src/B.kt", "beta|src/New.kt", "inner|src/I.kt"), rows("changes", "build", "path").sorted())
        assertEquals(0, inventory.getValue("unmatchedChangeCount").jsonPrimitive.int)
        assertEquals(listOf("alpha", "inner", "beta"), rows("revisions", "build"))
        assertEquals(1, rows("revisions", "since", "head").distinct().size)
        assertEquals(listOf("alpha", "beta", "inner").map { NodeId(it, ":", "compile").toString() }, rows("nodes", "id").distinct().sorted())
        assertContains(rows("omissions", "reason", "reference"), "Declared build folder is ignored by its Git repository|skipped")
    }

    @Test fun `node identities preserve separators and round trip`() {
        val values = listOf("fixture:foo-bar", "fixture:foo_bar", "fixture:foo:bar")
        assertEquals(values, values.map { NodeId.parse(it).toString() })
        assertEquals(3, values.map(NodeId::parse).toSet().size)
        assertEquals(model(), BuildModelReader.decode(BuildModelReader.encode(model())))
    }

    @Test fun `declaration scanning selects only build inputs and preserves ordering`() {
        val included = listOf("build.gradle.kts", "module/build.gradle.kts", "module/gradle.properties",
            "local.properties", "pnpm-workspace.yaml", "buildSrc/src/main/kotlin/Logic.kt",
            "dependeasy/gradle/src/main/kotlin/Plugin.kt", "dependeasy/model/src/main/kotlin/Model.kt",
            "dependeasy/toolchain/src/main/kotlin/Toolchain.kt", "dependeasy/buildSrc/src/main/kotlin/Build.kt",
            "dependeasy/toolchain/src/contracts/kotlin/Contract.kt")
        val omitted = listOf("module/pnpm-workspace.yaml", "module/src/main/kotlin/App.kt",
            "buildSrc/src/test/kotlin/Test.kt", "dependeasy/gradle/src/test/kotlin/Test.kt",
            "buildSrc/src/main/kotlin/notes.txt", "dependeasy/other/src/main/kotlin/Other.kt",
            "build/ignored.gradle.kts", "node_modules/pkg/build.gradle.kts", ".git/ignored.gradle.kts")
        (included + omitted).forEach { path ->
            root.resolve(path).apply { parentFile.mkdirs(); writeText("") }
        }
        assertEquals(included.sorted(), BuildDeclarationInputs.files(root).map { it.relativeTo(root).invariantSeparatorsPath })
        assertEquals(included.sorted(), BuildDeclarationInputs.files(root.resolve(".")).map {
            it.relativeTo(root.resolve(".")).invariantSeparatorsPath
        })
        Files.createSymbolicLink(root.resolve("internal.gradle.kts").toPath(), root.resolve("build.gradle.kts").toPath())
        Files.createSymbolicLink(root.resolve("linked-directory").toPath(), root.resolve("module").toPath())
        Files.createSymbolicLink(root.resolve("missing.gradle.kts").toPath(), root.resolve("missing").toPath())
        val nested = root.resolve("nested").apply { mkdirs() }
        Files.createSymbolicLink(nested.resolve("outside.gradle.kts").toPath(), root.resolve("build.gradle.kts").toPath())
        assertTrue(BuildDeclarationInputs.files(nested).isEmpty())
        assertEquals((included + "internal.gradle.kts" + "nested/outside.gradle.kts").sorted(),
            BuildDeclarationInputs.files(root).map { it.relativeTo(root).invariantSeparatorsPath })
        val membership = BuildDeclarationInputs.membership(root)
        root.resolve("module/New.gradle.kts").writeText("plugins {}")
        assertNotEquals(membership, BuildDeclarationInputs.membership(root))
        assertTrue(root.resolve("module/New.gradle.kts").delete())
        assertEquals(membership, BuildDeclarationInputs.membership(root))
    }

    @Test fun `membership and compiled build logic invalidate declared facts`() {
        root.resolve("build.gradle.kts").writeText("plugins {}")
        val implementation = root.resolve("dependeasy/gradle/src/main/kotlin/Kernel.kt").apply {
            parentFile.mkdirs(); writeText("class Kernel")
        }
        val rootImplementation = root.resolve("buildSrc/src/main/kotlin/Handles.kt").apply {
            parentFile.mkdirs(); writeText("class Handles")
        }
        val pins = root.resolve("dependeasy/toolchain/src/main/kotlin/Versions.kt").apply {
            parentFile.mkdirs(); writeText("object Versions")
        }
        val options = root.resolve("dependeasy/toolchain/src/contracts/kotlin/BuildHandles.kt").apply {
            parentFile.mkdirs(); writeText("class BuildOption")
        }
        fun export() {
            val files = BuildDeclarationInputs.files(root).map {
                DeclarationInput("fixture", it.relativeTo(root).invariantSeparatorsPath, BuildModelReader.digest(it))
            }
            root.resolve(BuildModelReader.RelativePath).apply {
                parentFile.mkdirs(); writeText(BuildModelReader.encode(model().copy(declarations = files +
                    DeclarationInput("fixture", ".", BuildDeclarationInputs.membership(root), DeclarationInputKind.Membership))))
            }
        }
        export()
        BuildModelReader.read(root)
        implementation.writeText("class Kernel { fun changed() = true }")
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(root) }
        export()
        rootImplementation.writeText("class Handles { fun changed() = true }")
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(root) }
        export()
        pins.writeText("object Versions { const val Changed = true }")
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(root) }
        export()
        options.writeText("class BuildOption { val changed = true }")
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(root) }
        export()
        root.resolve("dependeasy/toolchain/src/contracts/kotlin/NewHandle.kt").writeText("class NewHandle")
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(root) }
        export()
        root.resolve("new/build.gradle.kts").apply { parentFile.mkdirs(); writeText("plugins {}") }
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(root) }
        export()
        val workspace = root.resolve("pnpm-workspace.yaml")
        workspace.writeText("packages: [web]")
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(root) }
        export()
        workspace.writeText("packages: [web, docs]")
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(root) }
        export()
        assertTrue(workspace.delete())
        assertFailsWith<IllegalArgumentException> { BuildModelReader.read(root) }
    }

    @Test fun `requiredHosts matches reference traversal on DAGs cycles ordered edges and foreign nodes`() {
        fun mk(name: String, platform: HostPlatform = HostPlatform.Portable, execution: ExecutionHost? = null) =
            node.copy(id = NodeId("fixture", ":m", name), host = HostRequirement(platform, execution))

        val a = mk("a", HostPlatform.Linux, ExecutionHost.Worker)
        val b = mk("b", HostPlatform.Portable, null)
        val c = mk("c", HostPlatform.Macos, null)
        val d = mk("d", HostPlatform.Portable, ExecutionHost.Local)
        val e = mk("e", HostPlatform.Linux, null)
        val f = mk("f", HostPlatform.Portable, ExecutionHost.Worker)
        val g = mk("g", HostPlatform.Portable, null)
        val foreign = NodeId("fixture", ":ext", "foreign")

        // Graph with: diamond (a->b->c, a->e->c), cycle (b<->f), self-loop (d->d),
        // OrderedAfter (g -OrderedAfter-> d should NOT inherit Local),
        // and foreign edge-only intermediate node (e -> foreign -> d).
        val m = model().copy(
            nodes = listOf(a, b, c, d, e, f, g),
            edges = listOf(
                Edge.Includes(a.id, b.id),
                Edge.Consumes(b.id, c.id, "out"),
                Edge.Includes(b.id, f.id),
                Edge.After(f.id, b.id),
                Edge.Includes(a.id, e.id),
                Edge.Includes(e.id, foreign),
                Edge.Includes(foreign, d.id),
                Edge.After(d.id, d.id),
                Edge.OrderedAfter(g.id, d.id),
            ),
        )

        fun referenceRequiredHost(model: BuildModel, id: NodeId): HostRequirement {
            val byId = model.nodes.associateBy { it.id }
            val prerequisites = model.edges.filter { it !is Edge.OrderedAfter }.groupBy { it.from }
            fun resolve(curr: NodeId, visited: Set<NodeId>): HostRequirement {
                val own = byId[curr]?.host ?: HostRequirement()
                if (curr in visited) return own
                val inherited = prerequisites[curr].orEmpty().map { resolve(it.to, visited + curr) }
                return HostRequirement(
                    if (own.platform == HostPlatform.Macos || inherited.any { it.platform == HostPlatform.Macos }) HostPlatform.Macos else own.platform,
                    if (own.execution == ExecutionHost.Local || inherited.any { it.execution == ExecutionHost.Local }) ExecutionHost.Local else own.execution,
                )
            }
            return resolve(id, emptySet())
        }

        val bulk = m.requiredHosts()
        assertEquals(m.nodes.size, bulk.size)
        for (n in m.nodes) {
            val expected = referenceRequiredHost(m, n.id)
            assertEquals(expected, bulk.getValue(n.id), "bulk mismatch for ${n.id}")
            assertEquals(expected, m.requiredHost(n.id), "single mismatch for ${n.id}")
        }
        // Foreign edge-only node and completely unknown node
        assertEquals(referenceRequiredHost(m, foreign), m.requiredHost(foreign))
        val unknown = NodeId("fixture", ":m", "missing")
        assertEquals(HostRequirement(), m.requiredHost(unknown))
        // OrderedAfter must NOT propagate Local to g
        assertEquals(HostRequirement(HostPlatform.Portable, null), bulk.getValue(g.id))
        // a inherits Macos via b->c and Local via e->foreign->d
        assertEquals(HostRequirement(HostPlatform.Macos, ExecutionHost.Local), bulk.getValue(a.id))
        // e keeps Linux platform while inheriting Local via foreign->d
        assertEquals(HostRequirement(HostPlatform.Linux, ExecutionHost.Local), bulk.getValue(e.id))
        // Serialization ignores @Transient cache
        assertEquals(m, BuildModelReader.decode(BuildModelReader.encode(m)))
    }
}
