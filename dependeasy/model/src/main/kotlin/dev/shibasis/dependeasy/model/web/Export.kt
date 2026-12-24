package dev.shibasis.dependeasy.model.web

import dev.shibasis.dependeasy.model.ReceiptStatus
import dev.shibasis.dependeasy.model.Workspace
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import kotlinx.serialization.Serializable
import java.io.File

object ExportProtocol {
    const val PlanOption = "dependeasy.exportPlan"
    const val PlanDirectory = "${GradleProtocol.PlanDirectory}/export"
    const val ReceiptDirectory = "${GradleProtocol.ReceiptDirectory}/export"
    const val Workspace = "build/dependeasy/export"
    const val OriginLabel = "GitOrigin-RevId"
    const val Scrubbed = "[private]"
}

@Serializable data class ExportMarker(val name: String, val pattern: String)

@Serializable data class ExportAllowance(val path: String, val rule: String, val lineHash: String)

@Serializable data class ExportCarry(val from: String, val into: String)

@Serializable data class ExportRewrite(val before: String, val after: String, val paths: List<String>)

@Serializable data class ExportModule(val name: String, val folders: List<String>)

@Serializable data class ExportFirst(val lastRevision: String, val squash: Boolean = true)

@Serializable data class ExportCut(val formerPaths: List<String> = emptyList())

@Serializable
data class ExportDeclaration(
    val repository: String,
    val url: String,
    val source: String,
    val author: String,
    val branch: String = "main",
    val sourceRef: String = "main",
    val placed: Boolean = false,
    val modules: List<ExportModule> = emptyList(),
    val privateModules: List<ExportModule> = emptyList(),
    val containers: List<String> = emptyList(),
    val files: List<String> = emptyList(),
    val excludes: List<String> = emptyList(),
    val submodules: String? = null,
    val carries: List<ExportCarry> = emptyList(),
    val rewrites: List<ExportRewrite> = emptyList(),
    val markers: List<ExportMarker> = emptyList(),
    val allowances: List<ExportAllowance> = emptyList(),
    val first: ExportFirst? = null,
    val cut: ExportCut? = null,
)

@Serializable data class ExportCommit(val sha: String, val tree: String, val origin: String? = null, val subject: String)

@Serializable data class ExportFinding(val path: String, val line: Int, val rule: String, val lineHash: String, val commit: String)

@Serializable data class ExportLeftOut(val path: String, val reason: String)

@Serializable
data class ExportPlan(
    val schema: Int = 1,
    val run: String,
    val repository: String,
    val url: String,
    val branch: String,
    val declarationDigest: String,
    val configurationDigest: String,
    val rootRevision: String,
    val publicHead: String?,
    val lastExported: String?,
    val squashed: Boolean,
    val range: String,
    val commits: List<ExportCommit>,
    val head: String,
    val tree: String,
    val leftOut: List<ExportLeftOut>,
    val removedFromPublic: List<String>,
    val gitlinks: Map<String, String>,
    val findings: List<ExportFinding>,
    val allowed: List<ExportFinding>,
    val refusals: List<String>,
    val runner: String,
    val plannedAtEpochMillis: Long,
)

@Serializable
data class ExportReceipt(
    val run: String,
    val repository: String,
    val action: String,
    val planDigest: String?,
    val head: String?,
    val publicBefore: String?,
    val publicAfter: String?,
    val result: ReceiptStatus,
    val message: String,
    val runner: String,
    val startedAtEpochMillis: Long,
    val finishedAtEpochMillis: Long,
)

@Serializable data class ExportCutRecord(val ref: String, val head: String, val lastRoot: String, val expressionsDigest: String, val commits: Int)

data class ExportBinaries(val java: String? = null, val copybara: String? = null, val gitleaks: String? = null,
    val filterRepo: String? = null, val python: String = "python3")

data class ExportCommand(val directory: File, val arguments: List<String>, val environment: Map<String, String> = emptyMap(), val input: String? = null)

data class ExportOutput(val exit: Int, val output: String, val error: String)
