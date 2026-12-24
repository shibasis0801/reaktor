package dev.shibasis.dependeasy

import dev.shibasis.dependeasy.model.WebBundle
import dev.shibasis.dependeasy.model.WebGenerator
import dev.shibasis.dependeasy.model.nativebuild.CMake
import dev.shibasis.dependeasy.model.web.Pnpm
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*

class BackendPipelineTest {
    @TempDir lateinit var directory: File

    private fun run(vararg tasks: String) = gradleRunner().withProjectDir(directory)
        .withPluginClasspath().withArguments(*tasks, "--configuration-cache", "--no-watch-fs", "--stacktrace").build()


    private fun prepareLock(pattern: String) {
        val root = directory.resolve("package.json")
        if (!root.exists()) root.writeText("""{"name":"fixture-root","private":true}""")
        directory.resolve("pnpm-workspace.yaml").writeText("packages:\n  - '$pattern'\n")
        directory.resolve("contract-base.json").writeText("{}")
        directory.resolve("build.gradle.kts").appendText("\ntasks.withType<dev.shibasis.dependeasy.web.WebContractTask>().configureEach { baseConfiguration.set(layout.projectDirectory.file(\"contract-base.json\")) }\n")
        run("pnpmLock")
    }

    @Test fun `incomplete registry packages recover from the frozen lock with configuration cache`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"repairFixture\"")
        directory.resolve("packages/tool/package.json").apply {
            parentFile.mkdirs()
            writeText("""{"name":"fixture-tool","private":true,"dependencies":{"is-number":"7.0.0"}}""")
        }
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy { javascript("tool", "packages/tool") }
        """.trimIndent())
        prepareLock("packages/*")
        val lock = directory.resolve("pnpm-lock.yaml").readText()
        assertEquals(TaskOutcome.SUCCESS, run("pnpmInstall").task(":pnpmInstall")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, run("pnpmInstall").task(":pnpmInstall")?.outcome)
        val packageMarker = directory.resolve("packages/tool/node_modules/is-number/package.json")
        assertTrue(packageMarker.delete())
        val repaired = run("pnpmInstall")
        assertContains(repaired.output, "Reusing configuration cache")
        assertContains(repaired.output, "Repairing incomplete pnpm registry packages")
        assertEquals(TaskOutcome.SUCCESS, repaired.task(":pnpmInstall")?.outcome)
        assertTrue(packageMarker.isFile)
        assertEquals(lock, directory.resolve("pnpm-lock.yaml").readText())
        assertEquals(TaskOutcome.UP_TO_DATE, run("pnpmInstall").task(":pnpmInstall")?.outcome)
    }

    @Test fun `frozen installs never rewrite locks and explicit lock updates reuse configuration cache`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"lockFixture\"")
        val first = directory.resolve("packages/first/package.json").apply {
            parentFile.mkdirs(); writeText("""{"name":"fixture-first","private":true}""")
        }
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy { javascript("first", "packages/first") }
        """.trimIndent())
        prepareLock("packages/*")
        val lock = directory.resolve("pnpm-lock.yaml")
        val original = lock.readText()
        first.writeText("""{"name":"fixture-first","private":true,"dependencies":{"fixture-second":"workspace:*"}}""")
        directory.resolve("packages/second/package.json").apply {
            parentFile.mkdirs(); writeText("""{"name":"fixture-second","private":true}""")
        }
        val failure = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("pnpmInstall", "--configuration-cache").buildAndFail()
        assertContains(failure.output, "OUTDATED_LOCKFILE")
        assertContains(failure.output, "run :pnpmLock and commit the updated pnpm-lock.yaml")
        assertEquals(original, lock.readText())
        assertEquals(TaskOutcome.SUCCESS, run("pnpmLock").task(":pnpmLock")?.outcome)
        assertNotEquals(original, lock.readText())
        assertContains(run("pnpmLock").output, "Reusing configuration cache")
        assertEquals(TaskOutcome.SUCCESS, run("pnpmInstall").task(":pnpmInstall")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, run("pnpmInstall").task(":pnpmInstall")?.outcome)
    }

    @Test fun `pnpm tracks declared workspaces outside product directory conventions`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"workspaceFixture\"")
        directory.resolve("packages/tool").mkdirs()
        directory.resolve("package.json").writeText("""
            {"name":"fixture","private":true,"workspaces":["packages/*"]}
        """.trimIndent())
        val manifest = directory.resolve("packages/tool/package.json")
        manifest.writeText("""{"name":"fixture-tool","version":"1.0.0"}""")
        directory.resolve("package-lock.json").writeText("""
            {"name":"fixture","lockfileVersion":3,"requires":true,"packages":{
                "":{"name":"fixture","workspaces":["packages/*"]},
                "node_modules/fixture-tool":{"resolved":"packages/tool","link":true},
                "packages/tool":{"name":"fixture-tool","version":"1.0.0"}}}
        """.trimIndent())
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy {
                val tool = javascript("tool", "packages/tool")
                workspace { val installWorkspace by artifacts { include(node(tool.install)) } }
                workspace {
                    val shipTool by artifacts { include(node(tool.install)) }
                    alias("shipTool", shipTool)
                    packageScripts()
                }
            }
        """.trimIndent())
        prepareLock("packages/*")
        directory.resolve("pnpm-workspace.yaml").writeText("packages: ['packages/*', '!packages/ignored'] # authored membership\n")
        val ignored = directory.resolve("packages/ignored/package.json").apply {
            parentFile.mkdirs(); writeText("""{"name":"ignored-fixture","private":true}""")
        }
        val installed = run("installWorkspace", "generatePackageScripts")
        assertEquals(TaskOutcome.UP_TO_DATE, installed.task(":generatePackageScripts")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, installed.task(":pnpmInstall")?.outcome)
        assertContains(directory.resolve("package.json").readText(), "./gradlew :shipTool")
        assertEquals(TaskOutcome.UP_TO_DATE, run("installWorkspace").task(":pnpmInstall")?.outcome)
        ignored.writeText("""{"name":"ignored-fixture","private":true,"description":"excluded change"}""")
        assertEquals(TaskOutcome.UP_TO_DATE, run("installWorkspace").task(":pnpmInstall")?.outcome)
        manifest.writeText("""{"name":"fixture-tool","version":"1.0.0","description":"changed"}""")
        assertEquals(TaskOutcome.SUCCESS, run("installWorkspace").task(":pnpmInstall")?.outcome)
        run("help")
        assertContains(run("help").output, "Reusing configuration cache")
        directory.resolve("pnpm-workspace.yaml").writeText("packages: ['packages/*', '!packages/ignored', 'outside/*']\n")
        val changedMembership = run("help")
        assertFalse(changedMembership.output.contains("Reusing configuration cache"))
        assertContains(changedMembership.output, "Pnpm workspace membership")
        assertContains(run("help").output, "Reusing configuration cache")
    }

    @Test fun `cmake stays lazy and tracks headers`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"nativeFixture\"")
        directory.resolve("cpp").mkdir()
        directory.resolve("cpp/CMakeLists.txt").writeText("""
            cmake_minimum_required(VERSION 3.22)
            project(sample LANGUAGES CXX)
            add_library(sample STATIC sample.cpp)
        """.trimIndent())
        directory.resolve("cpp/value.h").writeText("constexpr int value = 1;\n")
        directory.resolve("cpp/sample.cpp").writeText("#include \"value.h\"\nextern \"C\" int sample() { return value; }\n")
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy {
                val library = cmake("sample") { source = "cpp" }
                workspace { val nativeBuild by artifacts { include(node(library)) } }
            }
        """.trimIndent())
        assertNull(run("help").task(":sampleCMake"))
        assertFalse(directory.resolve("build/dependeasy/native").exists())
        run("exportBuildModel")
        val model = dev.shibasis.dependeasy.model.BuildModelReader.read(directory)
        gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("exportBuildModel", "--no-configuration-cache", "--stacktrace").build()
        val uncached = dev.shibasis.dependeasy.model.BuildModelReader.read(directory)
        assertEquals(model.nodes.associate { it.id to (it.inputs to it.kernel?.spec) },
            uncached.nodes.associate { it.id to (it.inputs to it.kernel?.spec) }, "Configuration cache must preserve CMake input metadata")
        assertContains(run("exportBuildModel").output, "Reusing configuration cache")
        val restored = dev.shibasis.dependeasy.model.BuildModelReader.read(directory)
        assertEquals(model.nodes.associate { it.id to (it.inputs to it.kernel?.spec) },
            restored.nodes.associate { it.id to (it.inputs to it.kernel?.spec) })
        assertEquals(TaskOutcome.SUCCESS, run("nativeBuild").task(":sampleCMake")?.outcome)
        val repeat = run("nativeBuild")
        assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(":sampleCMake")?.outcome)
        assertContains(repeat.output, "Reusing configuration cache")
        directory.resolve("cpp/value.h").writeText("constexpr int value = 2;\n")
        assertEquals(TaskOutcome.SUCCESS, run("nativeBuild").task(":sampleCMake")?.outcome)
        assertTrue(directory.resolve("build/dependeasy/native/sample/Release/libsample.a").isFile)
        assertTrue(directory.resolve("build/dependeasy/native/sample/Release/libsample.a").delete())
        assertEquals(TaskOutcome.SUCCESS, run("nativeBuild").task(":sampleCMake")?.outcome)
        assertTrue(directory.resolve("build/dependeasy/native/sample/Release/libsample.a").isFile)
    }

    @Test fun `pnpm tracks nested local manifests before installation`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"linkedFixture\"")
        directory.resolve("web").mkdir()
        directory.resolve("vendor/library/generated").mkdirs()
        directory.resolve("web/package.json").writeText("""
            {"name":"linked-fixture","version":"1.0.0","dependencies":{"local-library":"link:../vendor/library"}}
        """.trimIndent())
        directory.resolve("vendor/library/package.json").writeText("""
            {"name":"local-library","version":"1.0.0","dependencies":{"generated-library":"link:./generated"}}
        """.trimIndent())
        val generated = directory.resolve("vendor/library/generated/package.json")
        generated.writeText("""{"name":"generated-library","version":"1.0.0"}""")
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy {
                val web = javascript("linked", "web")
                workspace { val installLinked by artifacts { include(node(web.install)) } }
            }
            dev.shibasis.dependeasy.web.pnpm.PnpmWorkspace.get(project).install.get().sourceFiles.files
        """.trimIndent())
        prepareLock("web")
        assertEquals(TaskOutcome.SUCCESS, run("installLinked").task(":pnpmInstall")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, run("installLinked").task(":pnpmInstall")?.outcome)
        generated.writeText("""{"name":"generated-library","version":"1.0.0","description":"changed"}""")
        val changed = run("installLinked")
        assertEquals(TaskOutcome.SUCCESS, changed.task(":pnpmInstall")?.outcome)
        assertContains(changed.output, "Reusing configuration cache")
        run("help")
        assertContains(run("help").output, "Reusing configuration cache")
        generated.writeText("""{"name":"renamed-library","version":"1.0.0"}""")
        val renamed = run("help")
        assertFalse(renamed.output.contains("Reusing configuration cache"))
        assertContains(renamed.output, "Pnpm linked package inventory")
        assertContains(run("help").output, "Reusing configuration cache")
        assertTrue(generated.delete())
        val removed = run("help")
        assertFalse(removed.output.contains("Reusing configuration cache"))
        assertContains(removed.output, "Pnpm linked package inventory")
        assertContains(run("help").output, "Reusing configuration cache")
    }

    @Test fun `generated web assets feed the bundle and regenerate when removed`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"webFixture\"\ninclude(\"web\")")
        directory.resolve("build.gradle.kts").writeText("plugins { id(\"dev.shibasis.dependeasy.pipeline\") }\n")
        directory.resolve("web").mkdir()
        directory.resolve("web/package.json").writeText("""{"name":"fixture-web","version":"1.0.0"}""")
        directory.resolve("web/bundle.cjs").writeText("""
            const fs = require('node:fs');
            fs.mkdirSync('dist', {recursive: true});
            fs.copyFileSync('public/generated/asset.txt', 'dist/result.txt');
        """.trimIndent())
        directory.resolve("web/generate.cjs").writeText("""
            const fs = require('node:fs');
            fs.mkdirSync('public/generated', {recursive: true});
            fs.copyFileSync('source.txt', 'public/generated/asset.txt');
        """.trimIndent())
        directory.resolve("web/types.cjs").writeText("""
            require('node:fs').readFileSync('source.txt', 'utf8');
        """.trimIndent())
        val source = directory.resolve("web/source.txt")
        source.writeText("first")
        directory.resolve("web/build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.components.webApp
            import dev.shibasis.dependeasy.model.*
            plugins { id("dev.shibasis.dependeasy.web-app") }
            webApp(bundle = WebBundle.Node("bundle.cjs"),
                generators = listOf(WebGenerator.Node(PackageScript("generate:assets"), "generate.cjs", "public/generated")))
            tasks.withType<dev.shibasis.dependeasy.web.WebContractTask>().configureEach {
                baseConfiguration.set(rootProject.layout.projectDirectory.file("contract-base.json"))
            }
            tasks.withType<dev.shibasis.dependeasy.web.TypeScriptCheck>().configureEach {
                adapter.set(layout.projectDirectory.file("types.cjs"))
            }
        """.trimIndent())
        assertNull(run("help").task(":pnpmInstall"))
        prepareLock("web")
        val initial = run(":web:assembleWeb")
        assertEquals(TaskOutcome.SUCCESS, initial.task(":web:webGenerateAssets")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, initial.task(":web:webTypes")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, initial.task(":web:webBuild")?.outcome)
        val repeat = run(":web:assembleWeb")
        assertContains(repeat.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(":web:webGenerateAssets")?.outcome, repeat.output)
        assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(":web:webTypes")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, repeat.task(":web:webBuild")?.outcome)
        source.writeText("second")
        val changed = run(":web:assembleWeb")
        assertEquals(TaskOutcome.UP_TO_DATE, changed.task(":pnpmInstall")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, changed.task(":web:webGenerateAssets")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, changed.task(":web:webTypes")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, changed.task(":web:webBuild")?.outcome)
        assertEquals("second", directory.resolve("web/dist/result.txt").readText())
        assertTrue(directory.resolve("web/public/generated/asset.txt").delete())
        val recovered = run(":web:assembleWeb")
        assertEquals(TaskOutcome.SUCCESS, recovered.task(":web:webGenerateAssets")?.outcome, recovered.output)
        assertEquals(TaskOutcome.UP_TO_DATE, recovered.task(":web:webTypes")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, recovered.task(":web:webBuild")?.outcome)
        assertEquals("second", directory.resolve("web/public/generated/asset.txt").readText())
        assertEquals("second", directory.resolve("web/dist/result.txt").readText())
    }
    @Test fun `Kotlin exports follow install without creating an installation cycle`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"producerFixture\"\nenableFeaturePreview(\"TYPESAFE_PROJECT_ACCESSORS\")\ninclude(\"library\")")
        directory.resolve("package.json").writeText("""{"name":"producer-fixture","private":true}""")
        val source = directory.resolve("library/src/producer.js").apply {
            parentFile.mkdirs(); writeText("export const value = 42;\n")
        }
        directory.resolve("library/src/package.json").writeText("""{"name":"fixture-producer","main":"producer.js"}""")
        directory.resolve("library/build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.model.*
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            val installation = dependeasy.javascript("producer").install
            val exports = tasks.register<Sync>("exportKotlinLibrary") {
                dependsOn(installation)
                from("src/producer.js", "src/package.json")
                into(layout.buildDirectory.dir("producer"))
            }
            publishOutput(OutputKind.KotlinJsLibrary, exports.map { it.destinationDir }, producer = exports)
            val packageContract = tasks.register<dev.shibasis.dependeasy.web.WebContractTask>("libraryPackageContract") {
                component.set("libraryPackage")
                directory.set(layout.projectDirectory)
                packageLocations.put("fixture-producer", layout.buildDirectory.dir("producer").get().asFile.absolutePath)
                contract.set(layout.buildDirectory.file("web/library-package.json"))
            }
            publishOutput(OutputKind.KotlinJsPackageMetadata, packageContract.flatMap { it.contract }, producer = packageContract)
        """.trimIndent())
        directory.resolve("verify.mjs").writeText("""
            import { readFileSync } from 'node:fs';
            if (!readFileSync('library/build/producer/producer.js', 'utf8').includes('export const value')) throw new Error('Missing producer');
        """.trimIndent())
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.model.FileSet
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy {
                val consumer = javascript("consumer") {
                    kotlinLibraries(kotlinJsLibrary(projects.library))
                    sources("verify.mjs", "library/build/producer/producer.js")
                }
                workspace { val verifyExports by artifacts { include(consumer.tests(FileSet(listOf("verify.mjs")), consumer.installation)) } }
            }
            gradle.projectsEvaluated {
                configurations.filter { it.name.startsWith("dependeasy") && it.isCanBeResolved }.forEach {
                    check(it.state == org.gradle.api.artifacts.Configuration.State.UNRESOLVED) {
                        "Unused output resolved during configuration: " + it.name
                    }
                }
            }
        """.trimIndent())
        assertNull(run("help").task(":library:exportKotlinLibrary"))
        prepareLock("library")
        val first = run("verifyExports")
        assertEquals(TaskOutcome.SUCCESS, first.task(":library:exportKotlinLibrary")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, first.task(":consumerCheck")?.outcome)
        val repeated = run("verifyExports")
        assertContains(repeated.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.UP_TO_DATE, repeated.task(":consumerCheck")?.outcome)
        source.writeText("export const value = 43;\n")
        assertEquals(TaskOutcome.SUCCESS, run("verifyExports").task(":consumerCheck")?.outcome)
    }

}
