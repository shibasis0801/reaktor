package dev.shibasis.dependeasy.model.apple

import dev.shibasis.dependeasy.model.Build
import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.KernelSpec
import dev.shibasis.dependeasy.model.NodeId
import dev.shibasis.dependeasy.model.tools.AppleGradle
import dev.shibasis.dependeasy.model.tools.Xcodebuild
import kotlinx.serialization.json.*
import java.io.File

object AppleReleaseKernel {
    fun plan(spec: KernelSpec.ReleasePlan, androidApks: Map<String, String>, worker: NodeId?): ReleasePlan {
        val application = spec.host.targets.single { it.name == spec.host.applicationTarget }
        val base = spec.iosOutput
        val artifacts = linkedMapOf("iosArchive" to "$base/${spec.scheme}.xcarchive", "iosIpaDirectory" to "$base/ipa",
            "iosIpa" to "$base/ipa/${spec.ipaName}.ipa", "iosExportOptions" to "$base/ExportOptions.generated.plist",
            "iosSymbols" to "$base/ipa/archive-check.json", "iosSymbolUploadResult" to "$base/ipa/symbol-upload-result.json",
            "iosSymbolUploadReceipt" to "$base/ipa/crashlytics-symbols.json", "iosSigningRequest" to "build/dependeasy/apple/signing-request.json",
            "iosSigningConfig" to "build/dependeasy/apple/Signing.local.xcconfig", "iosFirebaseConfig" to "${spec.xcodeDirectory}/iosApp/GoogleService-Info.plist")
        val commands = linkedMapOf<String, ReleaseCommand>()
        val sourcePackages = "$base/SourcePackages"
        listOf("Debug", "Release").forEach { configuration ->
            val derived = "$base/${configuration.lowercase()}"
            artifacts["ios${configuration}DerivedData"] = derived
            artifacts["ios${configuration}App"] = "$derived/Build/Products/$configuration-iphoneos/${spec.scheme}.app"
            commands["ios${configuration}"] = Xcodebuild.build(spec, configuration, derived, sourcePackages = sourcePackages)
            if (configuration == "Release") {
                artifacts["iosCrashlyticsUploader"] = "$sourcePackages/checkouts/firebase-ios-sdk/Crashlytics/upload-symbols"
                commands["iosArchive"] = Xcodebuild.build(spec, configuration, derived, artifacts.getValue("iosArchive"), sourcePackages = sourcePackages)
            }
        }
        commands["iosExport"] = Xcodebuild.export(artifacts.getValue("iosArchive"), artifacts.getValue("iosIpaDirectory"), artifacts.getValue("iosExportOptions"))
        val distributionArtifacts = spec.distribution?.artifacts.orEmpty()
        require(distributionArtifacts.keys.intersect(artifacts.keys + spec.androidArtifacts.keys + androidApks.keys).isEmpty()) { "Distribution paths replace release artifacts" }
        artifacts.putAll(distributionArtifacts)
        artifacts.putAll(androidApks)
        artifacts.putAll(spec.androidArtifacts)
        spec.androidTasks.forEach { (key, task) ->
            commands[key] = AppleGradle.android(task, spec.host, spec.versionName, spec.buildNumber, key.contains("Release"))
        }
        val releaseApkTask = spec.androidTasks["androidRelease"]
        val releaseBundleTask = spec.androidTasks["androidReleaseBundle"]
        if (releaseApkTask != null && releaseBundleTask != null) {
            commands["androidCandidate"] = AppleGradle.android(listOf(releaseApkTask, releaseBundleTask), spec.host, spec.versionName, spec.buildNumber, release = true)
        }
        if (spec.webWorker.isNotBlank()) {
            commands["webDeploy"] = AppleGradle.deploy(requireNotNull(worker) { "Missing declared worker: ${spec.webWorker}" }, spec.host, spec.versionName, spec.buildNumber)
        }
        commands["iosArchiveCheck"] = AppleGradle.verify(spec.archiveCheckTask, spec.host, spec.versionName, spec.buildNumber)
        commands["iosSymbolUploadCheck"] = AppleGradle.verify(spec.symbolUploadCheckTask, spec.host, spec.versionName, spec.buildNumber)
        commands["iosSigning"] = AppleGradle.verify(spec.signingTask, spec.host, spec.versionName, spec.buildNumber)
        return ReleasePlan(product = spec.product, versionName = spec.versionName, buildNumber = spec.buildNumber,
            bundleId = application.bundleId, extensionBundleId = spec.host.targets.singleOrNull { it.name != spec.host.applicationTarget }?.bundleId,
            team = spec.host.team, artifacts = artifacts, commands = commands, distribution = resolveDistribution(spec))
    }

    private fun resolveDistribution(spec: KernelSpec.ReleasePlan): ReleaseDistribution? {
        var distribution = spec.distribution ?: return null
        val bundleId = spec.host.targets.single { it.name == spec.host.applicationTarget }.bundleId
        spec.androidFirebaseConfiguration?.let { path ->
            val config = BuildModelReader.json.parseToJsonElement(File(path).readText()).jsonObject
            val project = config.getValue("project_info").jsonObject
            val appId = distribution.firebaseAndroidAppId ?: config.getValue("client").jsonArray.firstOrNull {
                it.jsonObject["client_info"]?.jsonObject?.get("android_client_info")?.jsonObject
                    ?.get("package_name")?.jsonPrimitive?.content == bundleId
            }?.jsonObject?.get("client_info")?.jsonObject?.get("mobilesdk_app_id")?.jsonPrimitive?.content
            require(!appId.isNullOrBlank()) { "Unable to resolve Android Firebase app id for $bundleId" }
            distribution = distribution.copy(firebaseProjectId = project.getValue("project_id").jsonPrimitive.content,
                firebaseProjectNumber = project.getValue("project_number").jsonPrimitive.content.toLong(), firebaseAndroidAppId = appId)
        }
        spec.iosFirebaseConfiguration?.takeIf { distribution.firebaseIosAppId == null }?.let { path ->
            val document = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
                isXIncludeAware = false; isExpandEntityReferences = false
            }.newDocumentBuilder().parse(File(path))
            val children = document.documentElement.getElementsByTagName("dict").item(0).childNodes
            val values = (0 until children.length).map { children.item(it) }.filterIsInstance<org.w3c.dom.Element>()
                .chunked(2).filter { it.first().textContent in setOf("GOOGLE_APP_ID", "BUNDLE_ID") }.associate { (key, value) ->
                    require(key.tagName == "key" && value.tagName == "string") { "Invalid Firebase iOS configuration" }
                    key.textContent to value.textContent
                }
            val appId = values["GOOGLE_APP_ID"]
            require(values["BUNDLE_ID"] == bundleId && !appId.isNullOrBlank()) { "Unable to resolve iOS Firebase app id for $bundleId" }
            distribution = distribution.copy(firebaseIosAppId = appId)
        }
        return distribution
    }
}
