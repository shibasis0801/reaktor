package dev.shibasis.dependeasy.web.pnpm

import dev.shibasis.dependeasy.web.WebContractTask
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.nio.file.Files

@DisableCachingByDefault(because = "Synchronizes compiler-owned metadata and generated workspace membership in place")
abstract class KotlinWorkspaceMetadata : WebContractTask() {
    init {
        outputs.upToDateWhen {
            val metadata = workspaceMetadata.orNull?.asFile ?: return@upToDateWhen false
            if (!metadata.isFile) return@upToDateWhen false
            val owner = metadata.parentFile?.canonicalFile ?: return@upToDateWhen false
            val declared = runCatching {
                Json.parseToJsonElement(metadata.readText()).jsonObject["workspaces"]
                    ?.jsonArray?.mapTo(HashSet()) { it.jsonPrimitive.content }
            }.getOrNull() ?: return@upToDateWhen false
            fun children(parent: File) = parent.listFiles().orEmpty().filter {
                it.isDirectory && !Files.isSymbolicLink(it.toPath())
            }
            val candidates = children(owner.resolve("packages")) +
                children(owner.resolve("packages_imported")).flatMap(::children)
            candidates.none {
                it.resolve("package.json").isFile &&
                    it.relativeTo(owner).invariantSeparatorsPath !in declared
            }
        }
    }
}
