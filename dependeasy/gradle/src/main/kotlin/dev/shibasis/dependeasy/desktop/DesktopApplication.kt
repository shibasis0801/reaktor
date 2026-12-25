package dev.shibasis.dependeasy.desktop

import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.configuration.FrameworkOptions
import dev.shibasis.dependeasy.configuration.option
import dev.shibasis.dependeasy.configuration.resolve
import dev.shibasis.dependeasy.handles.node
import dev.shibasis.dependeasy.handles.publishOutput
import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.DesktopAppSpec
import dev.shibasis.dependeasy.model.Installer
import dev.shibasis.dependeasy.model.OptionSource
import dev.shibasis.dependeasy.model.OutputKind
import dev.shibasis.dependeasy.model.RuntimeImage
import dev.shibasis.dependeasy.model.jvm.JavaTool
import dev.shibasis.dependeasy.model.megabytes
import dev.shibasis.dependeasy.module.compiledJvmEntry
import dev.shibasis.dependeasy.module.entryClass
import dev.shibasis.dependeasy.toolchain.buildHost
import dev.shibasis.dependeasy.workspace.BuildWorkspace
import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.plugins.ApplicationPlugin
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.tasks.Jar
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.compose.ComposeExtension
import org.jetbrains.compose.desktop.DesktopExtension
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
import org.jetbrains.compose.desktop.application.tasks.AbstractProguardTask
import java.io.File
import java.io.Serializable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.inject.Inject

internal fun Project.desktopApplication(spec: DesktopAppSpec) {
    val declaration = extensions.findByType(SourceSite::class.java)
    val entry = compiledJvmEntry(ApplicationPlugin.TASK_RUN_NAME, CompilationRef.Main)
    val mac = buildHost.mac
    val sharing = resolve(FrameworkOptions.DesktopClassSharing)
    val application = extensions.getByType<ComposeExtension>().extensions.getByType<DesktopExtension>().application
    application.apply {
        mainClass = null
        javaHome = extensions.getByType<JavaToolchainService>().launcherFor {
            languageVersion.set(JavaLanguageVersion.of(Versions.SDK.Java.asInt))
        }.get().metadata.installationPath.asFile.absolutePath
        jvmArgs(*(JavaTool.nativeAccess(true) + "-Dcompose.application.configure.swing.globals=false").toTypedArray())
        if (mac) jvmArgs("-Dsun.java2d.metal=true", "-Dsun.java2d.opengl=false",
            "--add-exports=java.desktop/com.apple.eawt.event=ALL-UNNAMED")
        jvmArgs(*spec.runtime.properties.map { (name, value) -> "-D$name=$value" }.toTypedArray())
        spec.runtime.initialHeap?.let { jvmArgs("-Xms${it.megabytes}m") }
        jvmArgs(*spec.runtime.memory.jvmArgs().toTypedArray())
        nativeDistributions {
            targetFormats(*spec.installers.map { when (it) {
                Installer.Dmg -> TargetFormat.Dmg
                Installer.Msi -> TargetFormat.Msi
                Installer.Deb -> TargetFormat.Deb
            } }.toTypedArray())
            packageName = spec.packageName
            packageVersion = spec.version
            spec.outputDirectory?.let { outputBaseDir.set(project.file(it)) }
            when (spec.runtime.image) {
                RuntimeImage.Declared -> modules(*spec.modules.map { it.moduleName }.toTypedArray())
                RuntimeImage.Complete -> modules(*linkableModules(File(javaHome)).toTypedArray())
            }
            spec.icons.macOs?.let { macOS { iconFile.set(project.file(it)) } }
            spec.icons.windows?.let { windows { iconFile.set(project.file(it)) } }
            spec.icons.linux?.let { linux { iconFile.set(project.file(it)) } }
        }
        if (mac) jvmArgs("-Xdock:name=${nativeDistributions.packageName}")
        if (sharing.get().let { it.evidence.source != OptionSource.Default && it.value }) {
            val args = sharedClassArchive(jvmArgs, "${option(BuildOption.systemProperty("user.home")).get()}/.reaktor/cds", project.name)
            jvmArgs.clear()
            jvmArgs.addAll(args)
        }
    }
    tasks.withType<Jar>().configureEach {
        isZip64 = true
        exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA", "META-INF/*.EC")
    }
    val classSharingArguments = application.jvmArgs.filter {
        it == "-XX:+UseZGC" || it == "-XX:-UseCompressedOops" || it.startsWith("--add-") || it.startsWith("--enable-native-access")
    }.distinct()
    tasks.withType<AbstractJLinkTask>().configureEach {
        retainJavaLauncher(
            javaHome,
            destinationDir,
            sharing.map { it.value },
            providers.provider { classSharingArguments },
        )
    }
    val mainDistribution = application.nativeDistributions.outputBaseDir.dir("main/app")
    val distributable = tasks.withType(AbstractJPackageTask::class.java).matching {
        it.targetFormat == TargetFormat.AppImage && it.destinationDir.get().asFile == mainDistribution.get().asFile
    }
    val output = files(mainDistribution).builtBy(distributable)
    publishOutput(OutputKind.JvmDistribution, output)
    if (mac) {
        val install = tasks.register("install", InstallMacApplication::class.java) {
            group = "distribution"
            description = "Installs or updates ${spec.packageName}.app in ~/Applications. Quit the app before updating."
            sourceDirectory.set(mainDistribution.map { it.dir("${spec.packageName}.app") })
            destinationDirectory.set(File(option(BuildOption.systemProperty("user.home")).get(), "Applications/${spec.packageName}.app"))
            dependsOn(distributable)
        }
        BuildWorkspace.get(project).reference(project, install, null, Run.onDesktopSession().host, "jvm")
    }
    afterEvaluate {
        fun TaskProvider<out Task>.consumeEntry() {
            configure { declaration?.let { extensions.add(SourceSite::class.java, "dependeasyDeclaration", it) } }
            node(this).consumes(entry)
        }
        tasks.withType<JavaExec>().names.filter { it in setOf(ApplicationPlugin.TASK_RUN_NAME, "runRelease", "hotRun") }.forEach { name ->
            val task = tasks.named(name, JavaExec::class.java)
            task.configure {
                mainClass.set(entry.entryClass)
                if (mac) {
                    spec.icons.macOs?.let { project.file(it) }?.takeIf(File::isFile)?.let { icon ->
                        jvmArgs("-Xdock:icon=${icon.absolutePath}")
                    }
                }
                extensions.add(KernelSpec::class.java, "dependeasyKernel", KernelSpec.JvmProgram(CompilationRef.Main, entry.producer.id, spec.run, java = ToolRef("java", Versions.SDK.Java.asInt.toString())))
                spec.run.timeoutMillis?.let { timeout.set(java.time.Duration.ofMillis(it)) }
            }
            task.consumeEntry()
            BuildWorkspace.get(project).reference(project, task, null, spec.run.host, "jvm")
        }
        stableRuntime(tasks.named(ApplicationPlugin.TASK_RUN_NAME, JavaExec::class.java),
            File(option(BuildOption.systemProperty("user.home")).get(), ".reaktor/desktop-runtime"))
        tasks.withType<Test>().names.forEach { name ->
            BuildWorkspace.get(project).reference(project, tasks.named(name, Test::class.java), null,
                Run.onDesktopSession().host, "jvm")
        }
        tasks.withType<AbstractProguardTask>().names.forEach { name ->
            val task = tasks.named(name, AbstractProguardTask::class.java)
            task.configure { mainClass.set(entry.entryClass) }
            task.consumeEntry()
        }
        tasks.withType<Jar>().names.filter { it.endsWith("UberJarForCurrentOS") }.forEach { name ->
            val task = tasks.named(name, Jar::class.java)
            task.configure { manifest.attributes["Main-Class"] = entry.entryClass }
            task.consumeEntry()
        }
        tasks.withType<AbstractJPackageTask>().names.forEach { name ->
            val task = tasks.named(name, AbstractJPackageTask::class.java)
            task.configure { launcherMainClass.set(entry.entryClass) }
            task.consumeEntry()
        }
        tasks.withType<AbstractJPackageTask>().configureEach {
            if (sharing.get().value) {
                val base = launcherJvmArgs.get()
                val home = if (project.buildHost.windows) "\$USERPROFILE" else "\$HOME"
                launcherJvmArgs.set(files.elements.map { entries ->
                    sharedClassArchive(base, "$home/.reaktor/cds", packageName.get(), entries.map { it.asFile })
                })
            }
        }
    }
}

private val LinkerModules = setOf("jdk.jlink", "jdk.jpackage")

private fun linkableModules(javaHome: File): List<String> = File(javaHome, "release").readLines()
    .first { it.startsWith("MODULES=") }.substringAfter('=').trim('"').split(' ') - LinkerModules

data class MacNotarizationConfig(
    val appleIdEnv: String = "APPLE_NOTARY_APPLE_ID",
    val passwordEnv: String = "APPLE_NOTARY_PASSWORD",
    val teamIdEnv: String = "APPLE_NOTARY_TEAM_ID",
    val keychainProfileEnv: String = "APPLE_NOTARY_KEYCHAIN_PROFILE",
    val apiKeyPathEnv: String = "APPLE_NOTARY_KEY_PATH",
    val apiKeyIdEnv: String = "APPLE_NOTARY_KEY_ID",
    val apiIssuerEnv: String = "APPLE_NOTARY_ISSUER_ID",
    val appleIdProperty: String = "mac.notarization.appleId",
    val passwordProperty: String = "mac.notarization.password",
    val teamIdProperty: String = "mac.notarization.teamId",
    val keychainProfileProperty: String = "mac.notarization.keychainProfile",
    val apiKeyPathProperty: String = "mac.notarization.keyPath",
    val apiKeyIdProperty: String = "mac.notarization.keyId",
    val apiIssuerProperty: String = "mac.notarization.issuer",
    val staple: Boolean = true,
)

data class MacLaunchdPlistConfig(
    val label: String,
    val associatedBundleIdentifiers: List<String>,
    val programArguments: List<String> = emptyList(),
    val workingDirectory: String = "",
    val keepAlive: Boolean = true,
    val runAtLoad: Boolean = true,
    val processType: String = "Standard",
    val environmentVariables: Map<String, String> = emptyMap(),
    val standardOutPath: String = "",
    val standardErrorPath: String = "",
)

data class MacSigningConfig(
    val bundleId: String,
    val minimumSystemVersion: String = "14.0",
    val identityEnv: String = "MAC_DEVELOPER_ID_IDENTITY",
    val identityProperty: String = "mac.signing.identity",
    val keychainEnv: String = "MAC_SIGNING_KEYCHAIN",
    val keychainProperty: String = "mac.signing.keychain",
    val outOfProcessStudioRunner: Boolean = true,
    val allowJit: Boolean = true,
    val allowUnsignedExecutableMemory: Boolean = true,
    val expectedBundledMachOBinaries: Int = 19,
    val notarization: MacNotarizationConfig = MacNotarizationConfig(),
    val launchd: MacLaunchdPlistConfig? = null,
)

/**
 * Opt-in macOS Developer ID signing, notarization, Mach-O JAR repacking, and Login Items identity
 * configuration for a Compose Desktop application. Unsigned local builds stay working when no
 * Developer ID identity is supplied.
 */
fun Project.macSigning(config: MacSigningConfig) {
    val application = extensions.getByType<ComposeExtension>().extensions.getByType<DesktopExtension>().application
    val identity = resolveOption(config.identityProperty, config.identityEnv)
    val keychain = resolveOption(config.keychainProperty, config.keychainEnv)
    val entitlementsOut = layout.buildDirectory.file("mac-signing/entitlements.plist")
    val entitlementsTask = tasks.register("generateMacEntitlements", MacEntitlementsTask::class.java) {
        group = "distribution"
        description = "Generates macOS hardened-runtime entitlements."
        outOfProcessStudioRunner.set(config.outOfProcessStudioRunner)
        allowJit.set(config.allowJit)
        allowUnsignedExecutableMemory.set(config.allowUnsignedExecutableMemory)
        outputFile.set(entitlementsOut)
    }
    configureMacDistribution(application, config, identity.orNull, keychain.orNull, entitlementsOut)
    registerMacNativeAuditTask(config, identity, keychain)
    registerSealedMacDmgTask(application, config, identity, keychain, entitlementsOut)
    registerMacNotarizeTask(application, config)
    config.launchd?.let { registerMacLaunchdTask(it) }
    tasks.withType<AbstractJPackageTask>().configureEach { dependsOn(entitlementsTask) }
}

/**
 * Bundles a native helper executable inside the macOS `.app` bundle at
 * `Contents/Resources/<relativePath>` (default `bin/<name>`) with mode `0755`, signs it with
 * hardened runtime when Developer ID signing is enabled (or ad-hoc on Apple Silicon), and re-seals
 * the enclosing `.app` bundle signature before DMG or install tasks consume the app image.
 */
fun Project.bundleMacExecutable(
    name: String,
    source: Any,
    relativePath: String = "bin/$name",
) {
    require(name.isNotBlank() && '/' !in name && '\\' !in name) {
        "Bundled macOS executable name must be a plain file name: '$name'"
    }
    val segments = relativePath.split('/')
    val invalidSegment = segments.any { it.isEmpty() || it == "." || it == ".." }
    require(relativePath.isNotBlank() && !relativePath.startsWith('/') && !invalidSegment) {
        "Bundled macOS executable path must be a clean relative path under Contents/Resources: '$relativePath'"
    }
    if (!buildHost.mac) return
    val sourceFiles = files(source)
    val arm64Host = buildHost.arm
    val application = extensions.getByType<ComposeExtension>().extensions.getByType<DesktopExtension>().application
    afterEvaluate {
        val macOs = application.nativeDistributions.macOS
        val fallbackPrefix = macOs.bundleID?.takeIf { '.' in it }?.substringBeforeLast('.')?.plus(".")
        val resolvedPrefix = macOs.signing.prefix.orElse(providers.provider { fallbackPrefix.orEmpty() })
        tasks.withType<AbstractJPackageTask>().matching { it.targetFormat == TargetFormat.AppImage }.configureEach {
            dependsOn(sourceFiles)
            inputs.files(sourceFiles)
                .withPropertyName("bundledMacExecutable_$name")
                .withPathSensitivity(PathSensitivity.NAME_ONLY)
            inputs.property("bundledMacExecutablePath_$name", relativePath)
            doLast(
                objects.newInstance(
                    StageMacBundledExecutable::class.java,
                    sourceFiles,
                    relativePath,
                    destinationDir,
                    packageName,
                    macOs.signing.sign,
                    macOs.signing.identity,
                    macOs.signing.keychain,
                    resolvedPrefix,
                    macEntitlementsFile,
                    arm64Host,
                ),
            )
        }
    }
}

abstract class StageMacBundledExecutable @Inject constructor(
    private val sourceFiles: FileCollection,
    private val relativePath: String,
    private val destinationDir: DirectoryProperty,
    private val packageName: Property<String>,
    private val signingEnabled: Provider<Boolean>,
    private val signingIdentity: Provider<String>,
    private val signingKeychain: Provider<String>,
    private val signingPrefix: Provider<String>,
    private val entitlementsFile: RegularFileProperty,
    private val arm64Host: Boolean,
) : Action<Task>, Serializable {
    @get:Inject abstract val execOperations: ExecOperations

    override fun execute(task: Task) {
        val appDir = destinationDir.get().asFile.resolve("${packageName.get()}.app")
        check(appDir.isDirectory) { "Expected packaged macOS application bundle at $appDir" }
        val source = sourceFiles.singleFile
        check(source.isFile && source.length() > 0L) { "Missing bundled macOS executable: $source" }
        val resourcesDir = appDir.resolve("Contents/Resources").apply { mkdirs() }
        val target = resourcesDir.resolve(relativePath)
        check(target.canonicalFile.toPath().startsWith(resourcesDir.canonicalFile.toPath())) {
            "Bundled executable escapes Contents/Resources: $relativePath"
        }
        target.parentFile?.mkdirs()
        source.copyTo(target, overwrite = true)
        markExecutable0755(target)
        signBundledExecutableAndApp(target, appDir)
    }

    private fun markExecutable0755(file: File) {
        runCatching {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        }.onFailure {
            check(file.setExecutable(true, false)) { "Could not set executable permissions on $file" }
        }
    }

    private fun signBundledExecutableAndApp(executable: File, appDir: File) {
        val entitlements = entitlementsFile.orNull?.asFile?.takeIf(File::isFile)
        val rawIdentity = signingIdentity.orNull?.takeIf(String::isNotBlank)
        if (signingEnabled.getOrElse(false) && rawIdentity != null) {
            val identity = normalizeMacSigningIdentity(rawIdentity)
            val keychain = signingKeychain.orNull?.takeIf(String::isNotBlank)
            val prefix = signingPrefix.orNull?.takeIf(String::isNotBlank)
            codesign(executable, identity, keychain, prefix, entitlements = null, timestamp = true)
            codesign(appDir, identity, keychain, prefix, entitlements = entitlements, timestamp = true)
        } else if (arm64Host) {
            codesign(
                target = executable,
                identity = "-",
                keychain = null,
                prefix = null,
                entitlements = null,
                timestamp = false,
            )
            codesign(
                target = appDir,
                identity = "-",
                keychain = null,
                prefix = null,
                entitlements = entitlements,
                timestamp = false,
            )
        }
    }

    private fun codesign(
        target: File,
        identity: String,
        keychain: String?,
        prefix: String?,
        entitlements: File?,
        timestamp: Boolean,
    ) {
        val command = buildList {
            add("/usr/bin/codesign")
            add("--force")
            add("--options")
            add("runtime")
            if (timestamp) add("--timestamp")
            if (prefix != null) {
                add("--prefix")
                add(prefix)
            }
            if (keychain != null) {
                add("--keychain")
                add(keychain)
            }
            if (entitlements != null) {
                add("--entitlements")
                add(entitlements.absolutePath)
            }
            add("--sign")
            add(identity)
            add(target.absolutePath)
        }
        execOperations.exec { commandLine(command) }.assertNormalExitValue()
    }
}

private const val DEVELOPER_ID_PREFIX = "Developer ID Application: "
private const val APP_STORE_ID_PREFIX = "3rd Party Mac Developer Application: "

private fun normalizeMacSigningIdentity(identity: String): String = when {
    identity.startsWith(DEVELOPER_ID_PREFIX) -> identity
    identity.startsWith(APP_STORE_ID_PREFIX) -> identity
    else -> "$DEVELOPER_ID_PREFIX$identity"
}

private fun Project.resolveOption(propertyName: String, envName: String) =
    providers.gradleProperty(propertyName)
        .orElse(providers.environmentVariable(envName))
        .map { it.trim() }
        .filter { it.isNotEmpty() }

private fun Project.configureMacDistribution(
    application: org.jetbrains.compose.desktop.application.dsl.JvmApplication,
    config: MacSigningConfig,
    identity: String?,
    keychain: String?,
    entitlementsOut: org.gradle.api.provider.Provider<org.gradle.api.file.RegularFile>,
) {
    val notary = config.notarization
    val appleId = resolveOption(notary.appleIdProperty, notary.appleIdEnv).orNull
    val password = resolveOption(notary.passwordProperty, notary.passwordEnv).orNull
    val teamId = resolveOption(notary.teamIdProperty, notary.teamIdEnv).orNull
    application.nativeDistributions.macOS {
        bundleID = config.bundleId
        minimumSystemVersion = config.minimumSystemVersion
        if (identity != null) {
            this.entitlementsFile.set(entitlementsOut)
            this.runtimeEntitlementsFile.set(entitlementsOut)
            signing {
                sign.set(true)
                this.identity.set(identity)
                keychain?.let { this.keychain.set(it) }
            }
            if (appleId != null && password != null && teamId != null) {
                notarization {
                    this.appleID.set(appleId)
                    this.password.set(password)
                    this.teamID.set(teamId)
                }
            }
        } else {
            signing { sign.set(false) }
        }
    }
}

private fun Project.registerMacNativeAuditTask(
    config: MacSigningConfig,
    identity: org.gradle.api.provider.Provider<String>,
    keychain: org.gradle.api.provider.Provider<String>,
) {
    tasks.register("auditAndRepackMacNatives", MacNativeJarRepackTask::class.java) {
        group = "distribution"
        description = "Scans runtime JARs for Mach-O native binaries and re-signs them when Developer ID is configured."
        runtimeJars.from(configurations.named("runtimeClasspath"))
        expectedNativeCount.set(config.expectedBundledMachOBinaries)
        signingIdentity.set(identity)
        signingKeychain.set(keychain)
        manifestFile.set(layout.buildDirectory.file("mac-signing/macho-natives-manifest.txt"))
        repackedDirectory.set(layout.buildDirectory.dir("mac-signing/repacked-jars"))
    }
}

private fun Project.registerSealedMacDmgTask(
    application: org.jetbrains.compose.desktop.application.dsl.JvmApplication,
    config: MacSigningConfig,
    identity: org.gradle.api.provider.Provider<String>,
    keychain: org.gradle.api.provider.Provider<String>,
    entitlementsOut: org.gradle.api.provider.Provider<org.gradle.api.file.RegularFile>,
) {
    if (!buildHost.mac) return
    val appImageTasks = tasks.withType(AbstractJPackageTask::class.java).matching {
        it.targetFormat == TargetFormat.AppImage &&
            it.destinationDir.get().asFile == application.nativeDistributions.outputBaseDir.dir("main/app").get().asFile
    }
    tasks.register("packageSealedMacDmg", PackageSealedMacDmgTask::class.java) {
        group = "distribution"
        description = "Re-signs embedded JAR Mach-O binaries when Developer ID is configured, seals the .app (with bundled CLI), creates a compressed DMG + SHA256SUMS.txt."
        dependsOn(appImageTasks)
        appDirectory.set(application.nativeDistributions.outputBaseDir.dir("main/app/${application.nativeDistributions.packageName}.app"))
        dmgDirectory.set(application.nativeDistributions.outputBaseDir.dir("main/dmg"))
        packageName.set(application.nativeDistributions.packageName)
        packageVersion.set(application.nativeDistributions.packageVersion ?: "1.0.0")
        bundleId.set(config.bundleId)
        entitlementsFile.set(entitlementsOut)
        signingIdentity.set(identity)
        signingKeychain.set(keychain)
    }
}

private fun Project.registerMacNotarizeTask(
    application: org.jetbrains.compose.desktop.application.dsl.JvmApplication,
    config: MacSigningConfig,
) {
    val notary = config.notarization
    tasks.register("notarizeMacDistribution", MacNotarizeTask::class.java) {
        group = "distribution"
        description = "Submits a signed macOS DMG distribution to Apple notarytool and staples the ticket."
        mustRunAfter(tasks.matching { it.name == "packageSealedMacDmg" })
        distributionDirectory.set(application.nativeDistributions.outputBaseDir.dir("main/dmg"))
        appleId.set(resolveOption(notary.appleIdProperty, notary.appleIdEnv))
        password.set(resolveOption(notary.passwordProperty, notary.passwordEnv))
        teamId.set(resolveOption(notary.teamIdProperty, notary.teamIdEnv))
        keychainProfile.set(resolveOption(notary.keychainProfileProperty, notary.keychainProfileEnv))
        apiKeyPath.set(resolveOption(notary.apiKeyPathProperty, notary.apiKeyPathEnv))
        apiKeyId.set(resolveOption(notary.apiKeyIdProperty, notary.apiKeyIdEnv))
        apiIssuer.set(resolveOption(notary.apiIssuerProperty, notary.apiIssuerEnv))
        staple.set(notary.staple)
    }
}

private fun Project.registerMacLaunchdTask(launchd: MacLaunchdPlistConfig) {
    tasks.register("generateMacLaunchdPlist", MacLaunchdPlistTask::class.java) {
        group = "distribution"
        description = "Generates a launchd plist with AssociatedBundleIdentifiers for macOS Login Items attribution."
        label.set(launchd.label)
        associatedBundleIdentifiers.set(launchd.associatedBundleIdentifiers)
        programArguments.set(launchd.programArguments)
        workingDirectory.set(launchd.workingDirectory)
        keepAlive.set(launchd.keepAlive)
        runAtLoad.set(launchd.runAtLoad)
        processType.set(launchd.processType)
        environmentVariables.set(launchd.environmentVariables)
        standardOutPath.set(launchd.standardOutPath)
        standardErrorPath.set(launchd.standardErrorPath)
        outputFile.set(layout.buildDirectory.file("mac-signing/${launchd.label}.plist"))
    }
}

@DisableCachingByDefault(because = "Generates a small plist file")
abstract class MacEntitlementsTask : DefaultTask() {
    @get:Input abstract val outOfProcessStudioRunner: Property<Boolean>
    @get:Input abstract val allowJit: Property<Boolean>
    @get:Input abstract val allowUnsignedExecutableMemory: Property<Boolean>
    @get:OutputFile abstract val outputFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val out = outputFile.get().asFile
        out.parentFile?.mkdirs()
        out.writeText(
            renderMacEntitlementsPlist(
                outOfProcessStudioRunner = outOfProcessStudioRunner.get(),
                allowJit = allowJit.get(),
                allowUnsignedExecutableMemory = allowUnsignedExecutableMemory.get(),
            ),
        )
    }
}

@DisableCachingByDefault(because = "Generates a launchd plist file")
abstract class MacLaunchdPlistTask : DefaultTask() {
    @get:Input abstract val label: Property<String>
    @get:Input abstract val associatedBundleIdentifiers: ListProperty<String>
    @get:Input abstract val programArguments: ListProperty<String>
    @get:Input abstract val workingDirectory: Property<String>
    @get:Input abstract val keepAlive: Property<Boolean>
    @get:Input abstract val runAtLoad: Property<Boolean>
    @get:Input abstract val processType: Property<String>
    @get:Input abstract val environmentVariables: MapProperty<String, String>
    @get:Input abstract val standardOutPath: Property<String>
    @get:Input abstract val standardErrorPath: Property<String>
    @get:OutputFile abstract val outputFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val out = outputFile.get().asFile
        out.parentFile?.mkdirs()
        out.writeText(
            renderLaunchdPlistXml(
                MacLaunchdPlistConfig(
                    label = label.get(),
                    associatedBundleIdentifiers = associatedBundleIdentifiers.get(),
                    programArguments = programArguments.get(),
                    workingDirectory = workingDirectory.get(),
                    keepAlive = keepAlive.get(),
                    runAtLoad = runAtLoad.get(),
                    processType = processType.get(),
                    environmentVariables = environmentVariables.get(),
                    standardOutPath = standardOutPath.get(),
                    standardErrorPath = standardErrorPath.get(),
                ),
            ),
        )
    }
}

@DisableCachingByDefault(because = "Scans runtime JARs and optionally invokes macOS codesign")
abstract class MacNativeJarRepackTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val runtimeJars: ConfigurableFileCollection
    @get:Input abstract val expectedNativeCount: Property<Int>
    @get:Input @get:Optional abstract val signingIdentity: Property<String>
    @get:Input @get:Optional abstract val signingKeychain: Property<String>
    @get:OutputFile abstract val manifestFile: RegularFileProperty
    @get:OutputDirectory abstract val repackedDirectory: DirectoryProperty
    @get:Inject abstract val execOperations: ExecOperations

    @TaskAction
    fun auditAndRepack() {
        val identity = signingIdentity.orNull?.takeIf(String::isNotBlank)
        val keychain = signingKeychain.orNull?.takeIf(String::isNotBlank)
        val outDir = repackedDirectory.get().asFile.apply { mkdirs() }
        val discovered = mutableListOf<String>()
        val isMac = System.getProperty("os.name").lowercase().contains("mac")
        runtimeJars.files.filter { it.isFile && it.extension == "jar" }.sortedBy(File::getName).forEach { jar ->
            val entries = findMachOEntries(jar)
            if (entries.isEmpty()) return@forEach
            val signed = identity != null && isMac
            if (signed && identity != null) {
                repackSignedJar(jar, File(outDir, jar.name), entries.toSet(), identity, keychain)
            }
            entries.forEach { path -> discovered += "${jar.name}!$path|signed=$signed" }
        }
        val expected = expectedNativeCount.get()
        val manifest = buildString {
            appendLine("discovered=${discovered.size}")
            appendLine("expected=$expected")
            appendLine("signed=${identity != null}")
            discovered.forEach(::appendLine)
        }
        manifestFile.get().asFile.apply {
            parentFile?.mkdirs()
            writeText(manifest)
        }
        logger.lifecycle("Mach-O JAR audit: {} native binaries found (expected baseline {})", discovered.size, expected)
    }

    private fun repackSignedJar(
        source: File,
        target: File,
        machOEntries: Set<String>,
        identity: String,
        keychain: String?,
    ) {
        val scratch = Files.createTempDirectory("macho-repack-").toFile()
        try {
            ZipFile(source).use { zip ->
                writeRepackedEntries(zip, target, scratch, machOEntries, identity, keychain)
            }
        } finally {
            scratch.deleteRecursively()
        }
    }

    private fun writeRepackedEntries(
        zip: ZipFile,
        target: File,
        scratch: File,
        machOEntries: Set<String>,
        identity: String,
        keychain: String?,
    ) {
        ZipOutputStream(target.outputStream().buffered()).use { out ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val raw = zip.getInputStream(entry).use { it.readBytes() }
                val payload = if (entry.name in machOEntries) {
                    signMachOBytes(scratch, entry.name, raw, identity, keychain)
                } else {
                    raw
                }
                out.putNextEntry(ZipEntry(entry.name))
                out.write(payload)
                out.closeEntry()
            }
        }
    }

    private fun signMachOBytes(
        scratch: File,
        entryPath: String,
        raw: ByteArray,
        identity: String,
        keychain: String?,
    ): ByteArray {
        val temp = File(scratch, entryPath.substringAfterLast('/')).apply { writeBytes(raw) }
        val command = buildList {
            add("/usr/bin/codesign")
            add("--force")
            add("--options")
            add("runtime")
            add("--timestamp")
            if (keychain != null) {
                add("--keychain")
                add(keychain)
            }
            add("--sign")
            add(identity)
            add(temp.absolutePath)
        }
        execOperations.exec { commandLine(command) }.assertNormalExitValue()
        return temp.readBytes()
    }
}

@DisableCachingByDefault(because = "Re-signs embedded Mach-O JAR entries and builds a macOS DMG via hdiutil")
abstract class PackageSealedMacDmgTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val appDirectory: DirectoryProperty
    @get:OutputDirectory abstract val dmgDirectory: DirectoryProperty
    @get:Input abstract val packageName: Property<String>
    @get:Input abstract val packageVersion: Property<String>
    @get:Input abstract val bundleId: Property<String>
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val entitlementsFile: RegularFileProperty
    @get:Input @get:Optional abstract val signingIdentity: Property<String>
    @get:Input @get:Optional abstract val signingKeychain: Property<String>
    @get:Inject abstract val execOperations: ExecOperations

    @TaskAction
    fun packageDmg() {
        val sourceApp = appDirectory.get().asFile
        check(sourceApp.isDirectory) { "Expected .app bundle at $sourceApp" }
        val outDir = dmgDirectory.get().asFile.apply { mkdirs() }
        val name = packageName.get()
        val version = packageVersion.get()
        val rawIdentity = signingIdentity.orNull?.takeIf(String::isNotBlank)
        val identity = rawIdentity?.let(::normalizeMacSigningIdentity)
        val keychain = signingKeychain.orNull?.takeIf(String::isNotBlank)
        val entitlements = entitlementsFile.orNull?.asFile?.takeIf(File::isFile)
        val staging = Files.createTempDirectory("sealed-dmg-stage-").toFile()
        try {
            val stagedApp = File(staging, "$name.app")
            execOperations.exec { commandLine("/bin/cp", "-a", sourceApp.absolutePath, stagedApp.absolutePath) }
                .assertNormalExitValue()
            if (identity != null) {
                repackSignedJarsInApp(stagedApp, identity, keychain)
                sealBundledApp(stagedApp, identity, keychain, entitlements)
            }
            verifyBundleSignature(stagedApp)
            Files.createSymbolicLink(staging.toPath().resolve("Applications"), java.nio.file.Path.of("/Applications"))
            val arch = if (System.getProperty("os.arch").lowercase() in setOf("aarch64", "arm64")) "arm64" else "x64"
            val dmg = File(outDir, "$name-$version-$arch.dmg")
            if (dmg.exists()) dmg.delete()
            execOperations.exec {
                commandLine(
                    "/usr/bin/hdiutil", "create",
                    "-volname", name,
                    "-srcfolder", staging.absolutePath,
                    "-ov", "-format", "UDZO",
                    dmg.absolutePath,
                )
            }.assertNormalExitValue()
            if (identity != null) {
                codesignTarget(dmg, identity, keychain, prefix = null, entitlements = null, timestamp = true)
            }
            val checksum = sha256Hex(dmg)
            File(outDir, "SHA256SUMS.txt").writeText("$checksum  ${dmg.name}\n")
            logger.lifecycle("Packaged sealed DMG: {} ({} bytes, sha256={})", dmg, dmg.length(), checksum)
        } finally {
            deleteTreeNoFollow(staging.toPath())
        }
    }

    private fun repackSignedJarsInApp(appDir: File, identity: String, keychain: String?) {
        val jarsDir = File(appDir, "Contents/app")
        val jars = jarsDir.listFiles { file -> file.isFile && file.extension == "jar" }?.sortedBy(File::getName).orEmpty()
        var signedCount = 0
        jars.forEach { jar ->
            val entries = findMachOEntries(jar)
            if (entries.isEmpty()) return@forEach
            val tempJar = File(jarsDir, ".${jar.name}.signed")
            val scratch = Files.createTempDirectory("macho-app-repack-").toFile()
            try {
                ZipFile(jar).use { zip ->
                    ZipOutputStream(tempJar.outputStream().buffered()).use { out ->
                        val all = zip.entries()
                        while (all.hasMoreElements()) {
                            val entry = all.nextElement()
                            val raw = zip.getInputStream(entry).use { it.readBytes() }
                            val payload = if (entry.name in entries) {
                                signedCount++
                                signMachOEntry(scratch, entry.name, raw, identity, keychain)
                            } else {
                                raw
                            }
                            out.putNextEntry(ZipEntry(entry.name))
                            out.write(payload)
                            out.closeEntry()
                        }
                    }
                }
                Files.move(tempJar.toPath(), jar.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tempJar.delete()
                deleteTreeNoFollow(scratch.toPath())
            }
        }
        logger.lifecycle("Re-signed {} embedded Mach-O binaries inside {} runtime JARs", signedCount, jars.size)
    }

    private fun signMachOEntry(scratch: File, entryPath: String, raw: ByteArray, identity: String, keychain: String?): ByteArray {
        val temp = File(scratch, entryPath.substringAfterLast('/')).apply { writeBytes(raw) }
        codesignTarget(temp, identity, keychain, prefix = null, entitlements = null, timestamp = true)
        return temp.readBytes()
    }

    private fun sealBundledApp(appDir: File, identity: String, keychain: String?, entitlements: File?) {
        val prefix = bundleId.get().takeIf { '.' in it }?.substringBeforeLast('.')?.plus(".")
        val bundledBinDir = File(appDir, "Contents/Resources/bin")
        bundledBinDir.listFiles()?.filter { it.isFile && it.canExecute() }?.forEach { binary ->
            codesignTarget(binary, identity, keychain, prefix = prefix, entitlements = null, timestamp = true)
        }
        codesignTarget(appDir, identity, keychain, prefix = prefix, entitlements = entitlements, timestamp = true)
    }

    private fun codesignTarget(
        target: File,
        identity: String,
        keychain: String?,
        prefix: String?,
        entitlements: File?,
        timestamp: Boolean,
    ) {
        val command = buildList {
            add("/usr/bin/codesign")
            add("--force")
            add("--options")
            add("runtime")
            if (timestamp) add("--timestamp")
            if (prefix != null) {
                add("--prefix")
                add(prefix)
            }
            if (keychain != null) {
                add("--keychain")
                add(keychain)
            }
            if (entitlements != null) {
                add("--entitlements")
                add(entitlements.absolutePath)
            }
            add("--sign")
            add(identity)
            add(target.absolutePath)
        }
        execOperations.exec { commandLine(command) }.assertNormalExitValue()
    }

    private fun verifyBundleSignature(appDir: File) {
        execOperations.exec {
            commandLine("/usr/bin/codesign", "--verify", "--deep", "--strict", appDir.absolutePath)
        }.assertNormalExitValue()
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

@DisableCachingByDefault(because = "Submits a build artifact to Apple notarytool")
abstract class MacNotarizeTask : DefaultTask() {
    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val distributionDirectory: DirectoryProperty
    @get:Input @get:Optional abstract val appleId: Property<String>
    @get:Input @get:Optional abstract val password: Property<String>
    @get:Input @get:Optional abstract val teamId: Property<String>
    @get:Input @get:Optional abstract val keychainProfile: Property<String>
    @get:Input @get:Optional abstract val apiKeyPath: Property<String>
    @get:Input @get:Optional abstract val apiKeyId: Property<String>
    @get:Input @get:Optional abstract val apiIssuer: Property<String>
    @get:Input abstract val staple: Property<Boolean>
    @get:Inject abstract val execOperations: ExecOperations

    @TaskAction
    fun notarize() {
        val dmg = distributionDirectory.get().asFile.listFiles { file -> file.extension == "dmg" }
            ?.maxByOrNull(File::lastModified)
            ?: throw GradleException("No DMG artifact found in ${distributionDirectory.get().asFile}")
        val command = notaryCommand(dmg)
        execOperations.exec { commandLine(command) }.assertNormalExitValue()
        if (staple.get()) {
            execOperations.exec { commandLine("/usr/bin/xcrun", "stapler", "staple", dmg.absolutePath) }
                .assertNormalExitValue()
            // Stapling appends the notarization ticket to the DMG, changing its digest; refresh SHA256SUMS.txt.
            val checksum = sha256Hex(dmg)
            File(dmg.parentFile, "SHA256SUMS.txt").writeText("$checksum  ${dmg.name}\n")
            logger.lifecycle("Refreshed SHA256SUMS.txt after stapling: {} ({})", dmg.name, checksum)
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun notaryCommand(artifact: File): List<String> {
        val profile = keychainProfile.orNull?.takeIf(String::isNotBlank)
        if (profile != null) {
            return listOf(
                "/usr/bin/xcrun", "notarytool", "submit", artifact.absolutePath,
                "--keychain-profile", profile, "--wait",
            )
        }
        val key = apiKeyPath.orNull?.takeIf(String::isNotBlank)
        val keyId = apiKeyId.orNull?.takeIf(String::isNotBlank)
        val issuer = apiIssuer.orNull?.takeIf(String::isNotBlank)
        if (key != null && keyId != null && issuer != null) {
            return listOf(
                "/usr/bin/xcrun", "notarytool", "submit", artifact.absolutePath,
                "--key", key, "--key-id", keyId, "--issuer", issuer, "--wait",
            )
        }
        val id = appleId.orNull?.takeIf(String::isNotBlank)
            ?: throw GradleException(
                "Configure APPLE_NOTARY_KEYCHAIN_PROFILE, APPLE_NOTARY_KEY_PATH/KEY_ID/ISSUER_ID, or APPLE_NOTARY_APPLE_ID/TEAM_ID/PASSWORD",
            )
        val team = teamId.orNull?.takeIf(String::isNotBlank)
            ?: throw GradleException("Missing Apple notarization team id")
        val secret = password.orNull?.takeIf(String::isNotBlank)
            ?: throw GradleException("Missing Apple notarization app-specific password")
        return listOf(
            "/usr/bin/xcrun", "notarytool", "submit", artifact.absolutePath,
            "--apple-id", id, "--team-id", team, "--password", secret, "--wait",
        )
    }
}

private const val PLIST_HEADER = """<?xml version="1.0" encoding="UTF-8"?>"""
private const val PLIST_DOCTYPE =
    """<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">"""

internal fun renderMacEntitlementsPlist(
    outOfProcessStudioRunner: Boolean,
    allowJit: Boolean = true,
    allowUnsignedExecutableMemory: Boolean = true,
): String = buildString {
    appendLine(PLIST_HEADER)
    appendLine(PLIST_DOCTYPE)
    appendLine("""<plist version="1.0">""")
    appendLine("<dict>")
    if (allowJit) {
        appendLine("    <key>com.apple.security.cs.allow-jit</key>")
        appendLine("    <true/>")
    }
    if (allowUnsignedExecutableMemory) {
        appendLine("    <key>com.apple.security.cs.allow-unsigned-executable-memory</key>")
        appendLine("    <true/>")
    }
    if (!outOfProcessStudioRunner) {
        appendLine("    <key>com.apple.security.cs.disable-library-validation</key>")
        appendLine("    <true/>")
    }
    appendLine("</dict>")
    appendLine("</plist>")
}

internal fun renderLaunchdPlistXml(config: MacLaunchdPlistConfig): String {
    require(config.label.isNotBlank()) { "Launchd label is required" }
    require(config.associatedBundleIdentifiers.isNotEmpty()) { "AssociatedBundleIdentifiers is required" }
    return buildString {
        appendLine(PLIST_HEADER)
        appendLine(PLIST_DOCTYPE)
        appendLine("""<plist version="1.0"><dict>""")
        appendLine("<key>Label</key><string>${xmlEscape(config.label)}</string>")
        append("<key>AssociatedBundleIdentifiers</key><array>")
        config.associatedBundleIdentifiers.forEach { append("<string>${xmlEscape(it)}</string>") }
        appendLine("</array>")
        if (config.programArguments.isNotEmpty()) {
            append("<key>ProgramArguments</key><array>")
            config.programArguments.forEach { append("<string>${xmlEscape(it)}</string>") }
            appendLine("</array>")
        }
        if (config.workingDirectory.isNotBlank()) {
            appendLine("<key>WorkingDirectory</key><string>${xmlEscape(config.workingDirectory)}</string>")
        }
        appendLine("<key>KeepAlive</key><${config.keepAlive}/>")
        appendLine("<key>RunAtLoad</key><${config.runAtLoad}/>")
        appendLine("<key>ProcessType</key><string>${xmlEscape(config.processType)}</string>")
        if (config.environmentVariables.isNotEmpty()) {
            append("<key>EnvironmentVariables</key><dict>")
            config.environmentVariables.forEach { (k, v) ->
                append("<key>${xmlEscape(k)}</key><string>${xmlEscape(v)}</string>")
            }
            appendLine("</dict>")
        }
        if (config.standardOutPath.isNotBlank()) {
            appendLine("<key>StandardOutPath</key><string>${xmlEscape(config.standardOutPath)}</string>")
        }
        if (config.standardErrorPath.isNotBlank()) {
            appendLine("<key>StandardErrorPath</key><string>${xmlEscape(config.standardErrorPath)}</string>")
        }
        appendLine("</dict></plist>")
    }
}

private fun findMachOEntries(jar: File): List<String> {
    val found = mutableListOf<String>()
    ZipFile(jar).use { zip ->
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory || entry.name.endsWith(".class")) continue
            val header = ByteArray(8)
            val read = zip.getInputStream(entry).use { it.read(header) }
            if (read >= 8 && isMachOHeader(header)) found += entry.name
        }
    }
    return found.sorted()
}

private fun isMachOHeader(header: ByteArray): Boolean {
    val magic = ByteBuffer.wrap(header, 0, 4).order(ByteOrder.BIG_ENDIAN).int
    val second = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.BIG_ENDIAN).int
    return when (magic) {
        0xFEEDFACE.toInt(), 0xCEFAEDFE.toInt(), 0xFEEDFACF.toInt(), 0xCFFAEDFE.toInt() -> true
        0xCAFEBABE.toInt() -> second in 1..16
        0xBEBAFECA.toInt() -> Integer.reverseBytes(second) in 1..16
        else -> false
    }
}

private fun xmlEscape(value: String): String = value
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")

internal fun deleteTreeNoFollow(root: java.nio.file.Path) {
    if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
    Files.walkFileTree(
        root,
        object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun visitFile(
                file: java.nio.file.Path,
                attrs: java.nio.file.attribute.BasicFileAttributes,
            ): java.nio.file.FileVisitResult {
                Files.deleteIfExists(file)
                return java.nio.file.FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(
                dir: java.nio.file.Path,
                exc: java.io.IOException?,
            ): java.nio.file.FileVisitResult {
                Files.deleteIfExists(dir)
                return java.nio.file.FileVisitResult.CONTINUE
            }
        },
    )
}
