package dev.shibasis.reaktor.tooling

import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.devices.DeviceExchange
import dev.shibasis.dependeasy.model.workspace.GradlePlan
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import dev.shibasis.dependeasy.model.workspace.GradleRequest
import dev.shibasis.reaktor.tooling.delivery.BuildDeclarations
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class BuildDeclarationsTest {
    @Test
    fun registeredCompositeWithoutPackageBindsOnlyDeclaredGradleNodes() = fixture { directory ->
        val root = directory.canonicalFile
        assertTrue(root.resolve("package.json").delete())
        assertTrue(ProcessQuery.read(listOf("git", "init", "--quiet"), root).succeeded)
        root.resolve(ExternalFolders.PolicyFile).writeText("""{"compositeBuilds":["library"]}""")
        root.resolve("targets/extra/package.json").apply {
            parentFile.mkdirs()
            writeText("""{"scripts":{"unrelated":"node --version"}}""")
        }
        assertNull(JvmProjectDiscovery.locateRoot(root))
        val check = node("test", Effect.Verify, "library")
        report(root, check)
        val workspace = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root.resolve("library")))
        assertEquals(root.path, workspace.catalog.workspace.root)
        assertEquals(BuildDeclarations.Report, workspace.catalog.workspace.attributes["manifest"])
        val task = workspace.catalog.tasks.single()
        assertEquals(check.id.toString(), task.id.value)
        assertEquals("gradle", task.provider)
        assertEquals(TaskKind.Check, task.kind)
        assertEquals(SafetyClass.ReadOnly, task.safety.classification)
        assertEquals(check, BuildModelReader.decodeNode(task.attributes.getValue("buildNode")))
        val build = workspace.prepareIsolated(TaskInvocation(task.id))
        assertEquals(task.id, build.plan.taskId)
        val seal = assertNotNull(build.request.definitionSeal)
        val policy = root.resolve(ExternalFolders.PolicyFile)
        assertContains(seal.files, policy)
        assertContains(seal.files, root.resolve(BuildDeclarations.Report))
        assertEquals(seal.digest, seal.currentDigest())
        policy.writeText("""{"compositeBuilds":[]}""")
        assertNotEquals(seal.digest, seal.currentDigest())
    }

    @Test
    fun anExportAloneCannotReplaceOwnershipOrAnInvalidManifest() = fixture { directory ->
        val root = directory.canonicalFile
        val manifest = root.resolve("package.json")
        assertTrue(manifest.delete())
        assertTrue(ProcessQuery.read(listOf("git", "init", "--quiet"), root).succeeded)
        report(root, node("compile"))
        val discovery = JvmProjectDiscovery()
        assertNull(discovery.discoverWorkspace(root))
        root.resolve(ExternalFolders.PolicyFile).writeText("""{"compositeBuilds":["library"]}""")
        manifest.writeText("invalid")
        assertNull(discovery.discoverWorkspace(root))
    }

    @Test fun declarationsRetainTheirIdentityFactsAndSealedWrapperBinding() = fixture { root ->
        root.resolve("package.json").writeText("""{
            "name":"fixture","reaktor":{"targets":{"site":{"workspace":"targets/site","gradle":":","build":"buildAlias"},"obsolete":{"workspace":"targets/not-real","runtime":"worker","test":"version"}}},
            "workspaces":["targets/site"],"scripts":{"buildAlias":"./gradlew :artifacts","version":"node --version"},
            "dependeasy":{"generatedScripts":["buildAlias"]}
        }""")
        root.resolve("targets/site/package.json").apply { parentFile.mkdirs(); writeText("""{
            "name":"site","scripts":{"build":"../../gradlew :artifacts","preview":"node --version"},
            "dependeasy":{"generatedScripts":["build"]}
        }""") }
        report(root, node("artifacts"), node("checks", Effect.Verify))
        val workspace = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root))
        val build = workspace.prepareIsolated(TaskInvocation(TaskId("fixture:artifacts")),
            environment = mapOf("REAKTOR_ENVIRONMENT" to "fixture-local", "FIXTURE_SECRET" to "private-fixture"),
            sensitiveEnvironmentKeys = setOf("FIXTURE_SECRET"))
        assertEquals("fixture-local", root.resolve("build/planning-environment.txt").readText())
        assertEquals("fixture-local", build.request.environment["REAKTOR_ENVIRONMENT"])
        assertEquals("private-fixture", build.request.environment["FIXTURE_SECRET"])
        assertContains(build.request.sensitiveEnvironmentKeys, "FIXTURE_SECRET")
        val exported = BuildModelReader.readAllowingStale(root)
        assertEquals("fixture-local", exported.producer.version)
        val request = BuildModelReader.json.decodeFromString<GradleRequest>(File(build.request.argv.single { it.startsWith("-P${GradleProtocol.RequestOption}=") }.substringAfter("=")).readText())
        assertEquals(BuildModelReader.digest(BuildModelReader.encode(exported)), request.modelDigest)
        val check = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root)).prepareIsolated(TaskInvocation(TaskId("fixture:checks"),
            arguments = listOf("-Pfixture.label=delete-production-migration-secret")))
        assertEquals("gradle-lease", File(build.request.argv.first()).name)
        assertEquals(root.resolve(wrapperName).canonicalPath, build.request.argv[build.request.argv.indexOf("--") + 1])
        assertTrue(build.request.plan.artifacts.any { it.kind == "gradle-admission" })
        assertEquals(GradleProtocol.RunTask, build.request.argv[build.request.argv.indexOf("--") + 2])
        assertEquals(SafetyClass.LocalArtifactWrite, build.plan.safety.classification)
        assertEquals(SafetyClass.ReadOnly, check.plan.safety.classification)
        val definition = assertNotNull(build.request.definitionSeal)
        assertTrue(definition.files.containsAll(check.request.definitionSeal!!.files.filter { "/contracts/" !in it.path && "/plans/" !in it.path }))
        assertTrue(root.resolve(BuildDeclarations.Report).canonicalFile in definition.files)
        val task = workspace.catalog.tasks.single { it.id == build.plan.taskId }
        assertEquals(TaskKind.Build, task.kind)
        assertEquals(node("artifacts"), BuildModelReader.decodeNode(task.attributes.getValue("buildNode")))
        assertEquals(TaskProvenance("dependeasy", "fixture/build.gradle.kts:1"), task.provenance)
        assertEquals(listOf("export", "export"), root.resolve("build/exports.txt").readLines())
        assertNull(task.attributes["buildModel"])
        val ids = workspace.catalog.tasks.map { it.id.value }.toSet()
        assertFalse("npm/buildAlias" in ids)
        assertFalse("target/site/build" in ids)
        assertFalse("target/site/npm/build" in ids)
        assertFalse("target/not-real/test" in ids)
        assertFalse(workspace.catalog.targets.any { it.name == "not-real" })
        assertTrue("npm/version" in ids)
        assertTrue("target/site/npm/preview" in ids)
        assertEquals(2, workspace.catalog.tasks.count { "buildNode" in it.attributes })
        root.resolve("package.json").writeText(root.resolve("package.json").readText().replace(
            "\"reaktor\":{\"targets\":{\"site\":{\"workspace\":\"targets/site\",\"gradle\":\":\",\"build\":\"buildAlias\"},\"obsolete\":{\"workspace\":\"targets/not-real\",\"runtime\":\"worker\",\"test\":\"version\"}}},", ""))
        val modelOwned = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root.resolve("targets/site")))
        assertEquals(ids, modelOwned.catalog.tasks.map { it.id.value }.toSet())

        root.resolve("targets/CompanyOS/package.json").apply {
            parentFile.mkdirs()
            writeText("""{"name":"company-os","scripts":{"probe":"node --version"}}""")
        }
        report(root, node("artifacts"), node("checks", Effect.Verify),
            node("component").copy(id = NodeId("fixture", ":companyOs", "component")))
        val physicalTargets = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root)).catalog
        assertEquals(listOf("CompanyOS"), physicalTargets.targets.filter { it.name.equals("companyOs", true) }.map { it.name })
        assertEquals(listOf("target/CompanyOS/npm/probe"),
            physicalTargets.tasks.filter { it.attributes["script"] == "probe" }.map { it.id.value })
    }

    @Test fun typedPrerequisitesCarryPhysicalHostAndWriteAuthorityWithoutTaskNameInference() = fixture { root ->
        val device = node("innocentName", Effect.Verify).copy(host = HostRequirement(execution = ExecutionHost.Local),
            kernel = KernelRef("fixture.Device", spec = KernelSpec.DeviceFlow("android", "fixture.app", "fixture:app", listOf("flow.yaml"),
                "contract.json", emptyList(), ToolRef("runner", "1"))))
        val parent = node("checks", Effect.Verify)
        val selected = node("selected", Effect.Verify)
        val model = BuildModel(producer = Producer(version = "fixture"), builds = listOf(BuildIdentity("fixture", ".")), nodes = listOf(parent, device, selected),
            edges = listOf(Edge.Includes(parent.id, device.id), Edge.OrderedAfter(selected.id, device.id)))
        root.resolve(BuildDeclarations.Report).apply { parentFile.mkdirs(); writeText(BuildModelReader.encode(model)) }
        val declared = BuildDeclarations.read(root).single { it.node.id == parent.id }
        assertEquals(ExecutionHost.Local, declared.host.execution)
        assertEquals(SafetyClass.DeviceWrite, declared.safety)
        val ordered = BuildDeclarations.read(root).single { it.node.id == selected.id }
        assertEquals(HostRequirement(), ordered.host)
        assertEquals(SafetyClass.ReadOnly, ordered.safety)
        val workspace = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root))
        assertEquals(SafetyClass.DeviceWrite, workspace.catalog.tasks.single { it.id.value == "fixture:checks" }.safety.classification)
        assertTrue(workspace.catalog.tasks.none { it.provenance.source == "gradle-settings" })
    }

    @Test fun deviceExchangesAskBeforeTheyDriveBothPhones() = fixture { root ->
        val phone = KernelSpec.DeviceFlow("android", "fixture.app", "fixture:app", listOf("receive.yaml", "send.yaml"), "android.json", emptyList(), ToolRef("runner", "1"))
        val exchange = node("exchange", Effect.Verify).copy(host = HostRequirement(execution = ExecutionHost.Local), kernel = KernelRef("fixture.Exchange",
            spec = KernelSpec.DeviceExchange(listOf(phone, phone.copy(platform = "ios", contract = "ios.json")), "receive.yaml", "send.yaml", "MESSAGE", 90)))
        val model = BuildModel(producer = Producer(version = "fixture"), builds = listOf(BuildIdentity("fixture", ".")), nodes = listOf(exchange))
        root.resolve(BuildDeclarations.Report).apply { parentFile.mkdirs(); writeText(BuildModelReader.encode(model)) }
        assertEquals(SafetyClass.DeviceWrite, BuildDeclarations.read(root).single { it.node.id == exchange.id }.safety)
    }

    @Test fun planningFailureKeepsTheCauseBeforeALongTimingTrailer() = fixture { root ->
        report(root, node("artifacts"))
        root.resolve(wrapperName).writeText("""
            #!/usr/bin/env python3
            import sys
            if 'exportBuildModel' in sys.argv: sys.exit(0)
            print('discarded-prefix-' * 1000)
            print("Execution failed for task ':fixturePrerequisite'.")
            for index in range(32): print('fixture timing statistic ' + str(index))
            sys.exit(1)
        """.trimIndent() + "\n")
        val workspace = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root))
        val failure = assertFailsWith<IllegalStateException> {
            workspace.prepareIsolated(TaskInvocation(TaskId("fixture:artifacts")))
        }.message.orEmpty()
        assertContains(failure, "Gradle planning failed")
        assertContains(failure, "Execution failed for task ':fixturePrerequisite'.")
        assertContains(failure, "fixture timing statistic 31")
        assertFalse(failure.contains("discarded-prefix-".repeat(1000)))
    }

    @Test fun changedDeclarationsAreRejectedBeforePlanningAndExecution() = fixture { root ->
        report(root, node("artifacts"))
        val workspace = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root))
        val invocation = TaskInvocation(TaskId("fixture:artifacts"))
        val prepared = workspace.prepareIsolated(invocation)
        root.resolve("build.gradle.kts").appendText("\n")
        assertFailsWith<IllegalStateException> { workspace.prepareIsolated(invocation) }
        SupervisedProcessExecutor().use { executor ->
            assertFailsWith<IllegalArgumentException> { executor.start(prepared.request) }
        }
        assertEquals(listOf("fixture:build.gradle.kts"), BuildDeclarations.read(root).single().changedDeclarations)
    }

    @Test fun freshDefaultPlanningUsesOneWrapperAndRetainsTheExecutableSeal() = fixture { root ->
        report(root, node("artifacts"))
        val initial = BuildModelReader.read(root)
        root.resolve(BuildDeclarations.Report).writeText(BuildModelReader.encode(initial.copy(declarations = initial.declarations +
            DeclarationInput("fixture", "option:PATH:inherited", "inherited", DeclarationInputKind.Option,
                OptionValue("PATH", OptionType.String, System.getenv("PATH").orEmpty(), OptionSource.Environment)))))
        val workspace = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root))
        val invocation = TaskInvocation(TaskId("fixture:artifacts"))
        val prepared = workspace.prepareIsolated(invocation)
        workspace.prepareIsolated(invocation, environment = mapOf(
            "PATH" to System.getenv("PATH").orEmpty(), "REAKTOR_ENVIRONMENT" to "local"))
        assertFalse(root.resolve("build/exports.txt").exists())
        assertEquals(listOf(GradleProtocol.PlanTask, GradleProtocol.PlanTask),
            root.resolve("build/planning-invocations.txt").readLines())
        val request = File(prepared.request.argv.single { it.startsWith("-P${GradleProtocol.RequestOption}=") }.substringAfter('='))
        val contract = BuildModelReader.readRequest(request)
        assertEquals("fixture-context", contract.expectedContextDigest)
        assertEquals(BuildModelReader.digest(BuildModelReader.encode(BuildModelReader.read(root))), contract.modelDigest)
        request.appendText(" ")
        SupervisedProcessExecutor().use { executor ->
            assertFailsWith<IllegalArgumentException> { executor.start(prepared.request) }
        }
        val model = BuildModelReader.read(root)
        root.resolve(BuildDeclarations.Report).writeText(BuildModelReader.encode(model.copy(declarations = model.declarations +
            DeclarationInput("fixture", "option:PATH:old", "old-context", DeclarationInputKind.Option,
                OptionValue("PATH", OptionType.String, "old-context", OptionSource.Environment)))))
        assertNotNull(JvmProjectDiscovery().discoverWorkspace(root)).prepareIsolated(invocation,
            environment = mapOf("PATH" to System.getenv("PATH").orEmpty()))
        assertEquals(listOf("export"), root.resolve("build/exports.txt").readLines())
    }

    @Test fun aStaleModelKeepsItsBuildTasksMarkedAndPlanningExportsItOnceFirst() = fixture { root ->
        report(root, node("artifacts"))
        root.resolve("build.gradle.kts").appendText("\n")
        val workspace = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root))
        val task = workspace.catalog.tasks.single { it.id.value == "fixture:artifacts" }
        assertEquals("stale", task.attributes["buildModel"])
        assertEquals("fixture:build.gradle.kts", task.attributes["changedDeclarations"])
        assertContains(task.attributes["buildModelNote"].orEmpty(), "1 of its build files changed")
        assertNull(task.description)
        assertNull(task.unavailableReason)
        val prepared = workspace.prepareIsolated(TaskInvocation(task.id))
        assertEquals(GradleProtocol.RunTask, prepared.request.argv[prepared.request.argv.indexOf("--") + 2])
        assertEquals(listOf("export"), root.resolve("build/exports.txt").readLines())
        assertTrue(BuildModelReader.changedDeclarations(root, BuildModelReader.readAllowingStale(root)).isEmpty())
    }

    @Test fun planningRefusesANodeWhoseDeclarationReallyChangedAndNamesWhere() = fixture { root ->
        report(root, node("artifacts"))
        root.resolve("build.gradle.kts").appendText("\n")
        root.resolve("build/export-moves-nodes").writeText("")
        val workspace = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root))
        val failure = assertFailsWith<IllegalArgumentException> { workspace.prepareIsolated(TaskInvocation(TaskId("fixture:artifacts"))) }
        assertContains(failure.message.orEmpty(), "fixture/build.gradle.kts:2")
        assertContains(failure.message.orEmpty(), "refresh the catalog")
        root.resolve("build/export-moves-nodes").delete()
        root.resolve("build/export-drops-nodes").writeText("")
        root.resolve("build.gradle.kts").appendText("\n")
        val dropped = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root))
        assertContains(assertFailsWith<IllegalArgumentException> { dropped.prepareIsolated(TaskInvocation(TaskId("fixture:artifacts"))) }
            .message.orEmpty(), "no longer declared")
    }

    @Test fun requestedContextMayChangeOnlySpecAndBindingsWithoutSourceDrift() = fixture { root ->
        val execution = ProcessExecution(".", "tool", listOf("prod"), emptyList(), ToolRef("fixture", "1"), emptyList(), emptyList())
        val target = node("deploy", Effect.Deploy).copy(kernel = KernelRef("fixture.Kernel", spec = KernelSpec.Process(execution)),
            bindings = listOf(ServiceRef("fixture-prod")), environments = listOf(Environment("dev"), Environment("prod")))
        report(root, target)
        root.resolve("build/export-context").writeText("")
        fun prepare(environment: String) = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root)).prepareIsolated(
            TaskInvocation(TaskId("fixture:deploy"), arguments = listOf("-P${GradleProtocol.EnvironmentOption}=$environment")))
        val prepared = prepare("dev")
        val exported = BuildModelReader.readAllowingStale(root).nodes.single()
        assertEquals(listOf("dev"), (exported.kernel!!.spec as KernelSpec.Process).execution.arguments)
        assertEquals(listOf(ServiceRef("fixture-dev")), exported.bindings)
        assertEquals(SafetyClass.ProductionReversibleWrite, prepared.plan.safety.classification)
        assertFailsWith<IllegalArgumentException> { prepare("undeclared") }
        report(root, target)
        root.resolve("build/export-changes-host").writeText("")
        assertFailsWith<IllegalArgumentException> { prepare("dev") }
        root.resolve("build/export-changes-host").delete()
        report(root, target)
        root.resolve("build.gradle.kts").appendText("\n")
        assertContains(assertFailsWith<IllegalArgumentException> { prepare("dev") }.message.orEmpty(), "refresh the catalog")
    }

    @Test fun aModelFromANewerExporterKeepsTheWorkspaceDiscoverable() = fixture { root ->
        val file = report(root, node("artifacts"))
        file.writeText(file.readText().replace(Regex(""""type":\s*"[^"]+""""), """"type":"future""""))
        assertFails { BuildModelReader.readAllowingStale(root) }
        val workspace = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root))
        assertTrue(workspace.catalog.tasks.none { "buildNode" in it.attributes })
        assertEquals("fixture", workspace.catalog.workspace.name)
        assertTrue(gradleSourceRoots(root).unresolved)
    }

    @Test fun compositeOwnershipAndEveryEffectRemainVisible() = fixture { root ->
        report(root, node("artifacts"), node("checks", Effect.Verify, "library"),
            node("serve", Effect.Develop), node("deploy", Effect.Deploy),
            node("external").copy(kind = NodeKind.External, invocation = Invocation.Command(listOf(listOf("tool", "run")))))
        val workspace = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root))
        val targets = BuildDeclarations.read(root)
        assertEquals(5, targets.size)
        assertEquals(setOf(TaskKind.Build, TaskKind.Check, TaskKind.Develop, TaskKind.Deploy), targets.map { it.kind }.toSet())
        assertEquals(listOf(":library:checks"), BuildDeclarations.read(root).single { it.node.id.build == "library" }.tasks)
        assertNotNull(workspace.catalog.tasks.single { it.id.value == "fixture:external" }.unavailableReason)
        val deploy = workspace.prepareIsolated(TaskInvocation(TaskId("fixture:deploy")))
        assertEquals(SafetyClass.ProductionReversibleWrite, deploy.plan.safety.classification)
        assertEquals(5, workspace.catalog.tasks.count { "buildNode" in it.attributes })
    }

    @Test fun invalidAndStaleModelsFailClosedWhileHostRestrictionsStayExplicit() = fixture { root ->
        val platform = if (System.getProperty("os.name").lowercase().startsWith("mac")) HostPlatform.Linux else HostPlatform.Macos
        val file = report(root, node("native").copy(host = HostRequirement(platform)))
        val workspace = assertNotNull(JvmProjectDiscovery().discoverWorkspace(root))
        assertNotNull(workspace.catalog.tasks.single { it.id.value == "fixture:native" }.unavailableReason)
        assertFailsWith<IllegalStateException> { workspace.prepareIsolated(TaskInvocation(TaskId("fixture:native"))) }
        val valid = file.readText()
        file.writeText(BuildModelReader.encode(BuildModelReader.decode(valid).copy(schema = 1)))
        assertFailsWith<IllegalArgumentException> { BuildDeclarations.read(root) }
        file.writeText("malformed")
        assertFails { BuildDeclarations.read(root) }
    }

    private fun node(name: String, effect: Effect = Effect.Build, build: String = "fixture") = Node(
        NodeId(build, ":", name), NodeKind.Target, name, effect, HostRequirement(),
        SourceSite(build, "build.gradle.kts", 1), KernelRef("fixture.Kernel"), Invocation.Gradle(listOf(":$name")),
        inputs = listOf(FileSet(listOf("src"))), outputs = listOf(FileSet(listOf("build/out"))),
        tools = listOf(ToolRef("fixture", "1")))

    private fun report(root: File, vararg nodes: Node) = root.resolve(BuildDeclarations.Report).apply {
        parentFile.mkdirs()
        writeText(BuildModelReader.encode(BuildModel(producer = Producer(version = "fixture"),
            builds = listOf(BuildIdentity("fixture", "."), BuildIdentity("library", "library")),
            declarations = listOf(DeclarationInput("fixture", "build.gradle.kts", BuildModelReader.digest(root.resolve("build.gradle.kts")))),
            nodes = nodes.toList())))
    }

    private fun DiscoveredJvmWorkspace.prepareIsolated(invocation: TaskInvocation,
        environment: Map<String, String> = emptyMap(), sensitiveEnvironmentKeys: Set<String> = emptySet(),
        reviewedPlan: GradlePlan? = null): PreparedProcessExecution =
        prepare(invocation, environment + ("REMOTE_DEV_STATE" to File(catalog.workspace.root, "build/cluster-state").path),
            sensitiveEnvironmentKeys, reviewedPlan)

    private fun fixture(block: (File) -> Unit) {
        val root = Files.createTempDirectory("reaktor-build-declarations").toFile()
        try {
            root.resolve("package.json").writeText("""{"name":"fixture","reaktor":{}}""")
            root.resolve(wrapperName).apply {
                writeText("""
                    #!/usr/bin/env python3
                    import hashlib,json,os,sys
                    from pathlib import Path
                    root=Path(__file__).parent
                    if 'exportBuildModel' in sys.argv:
                      request=Path(next(arg.split('=',1)[1] for arg in sys.argv if arg.startswith('-Pdependeasy.gradleRequest=')))
                      assert request.parent==root/'build/dependeasy/contracts/gradle/requests'
                      assert request.name==hashlib.sha256(request.read_bytes()).hexdigest()+'.json'
                      assert request.stat().st_mode & 0o077 == 0
                      report=root/'build/dependeasy/model.json';model=json.loads(report.read_text())
                      assert any(node['id']==json.loads(request.read_text())['node'] for node in model['nodes'])
                      model['producer']['version']=os.environ.get('REAKTOR_ENVIRONMENT','fixture')
                      for declaration in model['declarations']:
                        if declaration['kind']=='Option':
                          option=declaration['option'];option['value']=os.environ.get(option.get('environment') or option['name'],'<absent>')
                        else: declaration['sha256']=hashlib.sha256((root/declaration['path']).read_bytes()).hexdigest()
                      if (root/'build/export-moves-nodes').exists():
                        for node in model['nodes']:node['declaredAt']['line']+=1
                      if (root/'build/export-drops-nodes').exists():model['nodes']=[]
                      if (root/'build/export-context').exists():
                        context=next(arg.split('=',1)[1] for arg in sys.argv if arg.startswith('-Pdependeasy.environment='))
                        for node in model['nodes']:
                          node['kernel']['spec']['execution']['arguments']=[context]
                          node['bindings']=['fixture-'+context]
                      if (root/'build/export-changes-host').exists():
                        for node in model['nodes']:node['host']['execution']='Local'
                      report.write_text(json.dumps(model))
                      with open(root/'build/exports.txt','a') as exports:exports.write('export\n')
                      sys.exit(0)
                    with open(root/'build/planning-invocations.txt','a') as calls:calls.write(sys.argv[1]+'\n')
                    request=Path(next(arg.split('=',1)[1] for arg in sys.argv if arg.startswith('-Pdependeasy.gradleRequest=')))
                    value=json.loads(request.read_text())
                    digest=hashlib.sha256(request.read_bytes()).hexdigest()
                    node=value['node'];task=':'+node['name']
                    if node['build']!='fixture':task=':'+node['build']+task
                    result={'schema':1,'node':node,'modelDigest':value['modelDigest'],'requestDigest':digest,
                      'contextDigest':'fixture-context','invocation':[task],'configuredMillis':3,
                      'tasks':[{'id':node,'dependencies':[]}]}
                    target=root/'build/dependeasy/plans'/(digest+'.json');target.parent.mkdir(parents=True,exist_ok=True)
                    target.write_text(json.dumps(result))
                    (root/'build/planning-environment.txt').write_text(os.environ.get('REAKTOR_ENVIRONMENT','absent'))
                """.trimIndent() + "\n")
                setExecutable(true)
            }
            root.resolve("settings.gradle.kts").writeText("rootProject.name = \"fixture\"\nincludeBuild(\"library\")\n")
            root.resolve("build.gradle.kts").writeText("\n")
            root.resolve("library").mkdir()
            root.resolve("library/settings.gradle.kts").writeText("rootProject.name = \"library\"\n")
            root.resolve("library/build.gradle.kts").writeText("\n")
            block(root)
        } finally { root.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir"))) }
    }
    private val wrapperName = if (System.getProperty("os.name").startsWith("Windows")) "gradlew.bat" else "gradlew"
}
