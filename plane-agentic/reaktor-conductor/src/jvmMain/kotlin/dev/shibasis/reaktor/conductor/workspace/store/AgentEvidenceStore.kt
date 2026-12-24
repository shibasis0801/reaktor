package dev.shibasis.reaktor.conductor.workspace.store

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.board.AgentArtifactPage
import dev.shibasis.reaktor.conductor.workspace.board.AgentCandidate
import dev.shibasis.reaktor.conductor.workspace.board.AgentCandidateCheck
import dev.shibasis.reaktor.conductor.workspace.board.AgentEvidenceEdge
import dev.shibasis.reaktor.conductor.workspace.board.AgentEvidenceGraph
import dev.shibasis.reaktor.conductor.workspace.board.AgentFinding
import dev.shibasis.reaktor.conductor.workspace.board.AgentGraphSubject
import dev.shibasis.reaktor.conductor.workspace.board.AgentLanding
import dev.shibasis.reaktor.conductor.workspace.board.AgentTaskEvidence
import dev.shibasis.reaktor.conductor.workspace.kind
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import dev.shibasis.reaktor.conductor.workspace.service.SourceCandidates
import dev.shibasis.reaktor.conductor.workspace.target
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

class AgentEvidenceStore(private val root: File, private val directory: Path) {
    private data class FileStamp(val size: Long, val modified: FileTime, val key: Any?)
    private data class CachedEvidence(val stamp: FileStamp, val value: AgentTaskEvidence)

    val artifacts = LocalAgentArtifacts(directory.resolve("artifacts"))
    private val candidates = SourceCandidates(root, artifacts)
    private val cache = LinkedHashMap<Path, CachedEvidence>(32, 0.75f, true)
    init { privateDirectory(directory.resolve("tasks")) }

    private fun stamp(path: Path): FileStamp? = try {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
        if (!attrs.isRegularFile) null else FileStamp(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey())
    } catch (_: NoSuchFileException) {
        null
    }

    @Synchronized fun get(taskId: String): AgentTaskEvidence {
        val path = path(taskId)
        val current = stamp(path)
        if (current == null) {
            cache.remove(path)
            return AgentTaskEvidence(taskId)
        }
        cache[path]?.takeIf { it.stamp == current }?.let { return it.value }
        val decoded = ConductorJson.decodeFromString(AgentTaskEvidence.serializer(), Files.readString(path))
        putCache(path, current, decoded)
        return decoded
    }

    private fun putCache(path: Path, stamp: FileStamp, value: AgentTaskEvidence) {
        cache[path] = CachedEvidence(stamp, value)
        while (cache.size > MaxCachedTasks) {
            val eldest = cache.entries.iterator()
            eldest.next()
            eldest.remove()
        }
    }
    @Synchronized fun capture(taskId: String, subjects: List<AgentGraphSubject> = emptyList()): AgentCandidate {
        val candidate = candidates.capture(subjects)
        recordCandidate(taskId, candidate)
        return candidate
    }
    @Synchronized internal fun recordCandidate(taskId: String, candidate: AgentCandidate) {
        val task = get(taskId)
        save(task.copy(candidates = (task.candidates.filterNot { it.id == candidate.id } + candidate).takeLast(100),
            acceptedCandidate = task.acceptedCandidate?.takeIf { it == candidate.id }))
    }
    @Synchronized internal fun snapshot(taskId: String, ref: ArtifactRef) {
        val task = get(taskId)
        require(ref.kind == "worktree-snapshot")
        save(task.copy(snapshots = (task.snapshots + ref).distinctBy { it.id }))
    }
    @Synchronized fun requireChecks(taskId: String, checks: List<String>): AgentTaskEvidence {
        require(checks.size <= 30 && checks.all { it.isNotBlank() && it.length <= 200 })
        return save(get(taskId).copy(requiredChecks = checks.distinct(), acceptedCandidate = null))
    }
    @Synchronized fun finding(taskId: String, finding: AgentFinding): AgentTaskEvidence = findings(taskId, listOf(finding))

    @Synchronized internal fun findings(taskId: String, findings: List<AgentFinding>): AgentTaskEvidence {
        val task = get(taskId)
        require(findings.map { it.id }.distinct().size == findings.size) { "Duplicate finding ids" }
        findings.forEach { finding ->
            val candidate = task.candidates.single { it.id == finding.candidateId }
            require(FindingIdPattern.matches(finding.id))
            require(finding.severity == "blocker" || finding.severity == "high" || finding.severity == "medium" || finding.severity == "low")
            require(finding.title.isNotBlank() && finding.title.length <= 300 && finding.detail.isNotBlank() && finding.detail.length <= 8000)
            require(finding.resolvedByCandidate == null && finding.resolution == null)
            finding.subject?.let { require(it in candidate.subjects) { "Unknown graph subject" } }
            require(finding.line.let { it == null || it > 0 })
            val path = finding.sourcePath ?: finding.subject?.sourcePath
            require(finding.line == null || path != null) { "A finding line requires a source file" }
            path?.let {
                val file = File(candidate.workspaceRoot, path).canonicalFile
                require(!File(path).isAbsolute && candidate.sourceRoots.any { file.toPath().startsWith(File(it).canonicalFile.toPath()) })
                require(path in candidate.changedFiles || candidate.subjects.any { it.sourcePath == path }) { "Finding source is outside candidate evidence" }
                require(file.isFile) { "Finding source does not exist in the candidate" }
                finding.line?.let { line ->
                    require(file.useLines { lines -> lines.take(line).count() == line }) { "Finding line is outside the source file" }
                }
            }
            val existing = task.findings.firstOrNull { it.id == finding.id }
            require(existing == null || existing == finding) { "Finding id already has different content" }
        }
        val added = findings.filter { finding -> task.findings.none { it.id == finding.id } }
        return if (added.isEmpty()) task else save(task.copy(findings = task.findings + added, acceptedCandidate = null))
    }
    @Synchronized fun resolve(taskId: String, findingId: String, candidateId: String, reason: String,
        checkId: String? = null, by: BoardActor? = null): AgentTaskEvidence {
        val task = get(taskId)
        require(task.candidates.any { it.id == candidateId })
        require(reason.isNotBlank() && reason.length <= 4000)
        val finding = task.findings.single { it.id == findingId }
        val checked = checkId?.let { id ->
            require(task.checks.any { it.id == id && it.candidateId == candidateId && it.source == "kernel" && it.result.outcome == CheckOutcome.Passed }) {
                "Resolution check has not passed for this candidate"
            }
            "Kernel check $id: "
        }
        val person = by?.takeIf { it.kind == BoardActorKind.Person }?.let {
            require(it.name.isNotBlank() && it.name.length <= 100) { "Name the person deciding the finding" }
            "Person ${it.name}: "
        }
        require(finding.candidateId != candidateId || checked != null || person != null) {
            "Dismissing a finding without a repair requires a passing kernel check or a person decision"
        }
        return save(task.copy(findings = task.findings.map {
            if (it.id == findingId) it.copy(resolvedByCandidate = candidateId, resolution = (person ?: checked).orEmpty() + reason) else it
        }, acceptedCandidate = null))
    }
    @Synchronized fun check(taskId: String, check: AgentCandidateCheck): AgentTaskEvidence {
        val task = get(taskId)
        require(task.candidates.any { it.id == check.candidateId })
        require(check.result.revision == check.candidateId) { "Check does not identify this candidate" }
        return save(task.copy(checks = task.checks.filterNot { it.id == check.id && it.candidateId == check.candidateId } + check, acceptedCandidate = null))
    }
    @Synchronized fun accept(taskId: String, candidateId: String): AgentTaskEvidence {
        val task = get(taskId)
        val candidate = task.candidates.single { it.id == candidateId }
        val now = if (File(candidate.workspaceRoot).canonicalFile == root.canonicalFile) candidates.capture(candidate.subjects)
            else SourceCandidates(File(candidate.workspaceRoot), artifacts, candidate.sourceRoots.map(::File)).capture(candidate.subjects)
        require(candidate.complete && now.complete && now.id == candidate.id) { "Source changed or candidate coverage is incomplete" }
        require(task.requiredChecks.isNotEmpty()) { "Declare acceptance checks first" }
        require(task.requiredChecks.all { id -> task.checks.any {
            it.id == id && it.candidateId == candidateId && it.result.outcome == CheckOutcome.Passed && it.source == "kernel"
        } }) { "Required kernel checks have not passed for this candidate" }
        require(task.findings.none { it.resolvedByCandidate != candidateId && it.severity in listOf("blocker", "high") }) { "Blocking findings need resolution evidence on this candidate" }
        return save(task.copy(acceptedCandidate = candidateId, approverVerified = false))
    }

    @Synchronized internal fun acceptPerson(taskId: String, candidateId: String, by: BoardActor): AgentTaskEvidence {
        require(by.kind == BoardActorKind.Person && by.name.isNotBlank() && by.name.length <= 100) { "Only a person accepts a graph candidate" }
        return save(accept(taskId, candidateId).copy(approverVerified = true))
    }
    @Synchronized internal fun landed(taskId: String, receipt: AgentLanding): AgentTaskEvidence {
        val task = get(taskId)
        require(task.approverVerified && task.acceptedCandidate == receipt.candidate) { "Landing must retain exact person acceptance" }
        require(receipt.commits.isNotEmpty() && receipt.commits.values.all { CommitHashPattern.matches(it) })
        require(task.landings.none { it.candidate == receipt.candidate }) { "Candidate already has a landing receipt" }
        return save(task.copy(landings = task.landings + receipt))
    }

    fun graph(taskId: String): AgentEvidenceGraph {
        val task = get(taskId)
        val edges = buildList {
            task.candidates.forEach { c ->
                add(AgentEvidenceEdge(taskId, "produces", c.id))
                c.subjects.forEach { add(AgentEvidenceEdge(c.id, "changes", it.ref)) }
            }
            task.findings.forEach { f ->
                add(AgentEvidenceEdge(f.producerRunId, "produces", f.id))
                add(AgentEvidenceEdge(f.id, "reviews", f.candidateId))
                f.resolvedByCandidate?.let { add(AgentEvidenceEdge(it, "resolves", f.id)) }
            }
            task.checks.forEach { add(AgentEvidenceEdge(it.id, "verifies", it.candidateId)) }
            task.acceptedCandidate?.let { add(AgentEvidenceEdge(taskId, "accepts", it)) }
        }
        return AgentEvidenceGraph(task, edges)
    }
    fun artifact(taskId: String, id: String, offset: Long = 0, limit: Int = 24000): AgentArtifactPage {
        val task = get(taskId)
        val refs = task.candidates.mapNotNull { it.diff } + task.checks.mapNotNull { it.result.log } + task.snapshots
        return artifacts.read(refs.firstOrNull { it.id == id } ?: error("Artifact is not attached to this task"), offset, limit)
    }
    private fun path(id: String): Path {
        require(TaskIdPattern.matches(id)) { "Invalid task id" }
        return directory.resolve("tasks/$id.json")
    }
    private fun save(task: AgentTaskEvidence): AgentTaskEvidence {
        val target = path(task.taskId)
        atomicWrite(target, ConductorJson.encodeToString(AgentTaskEvidence.serializer(), task))
        stamp(target)?.let { putCache(target, it, task) } ?: cache.remove(target)
        return task
    }

    private companion object {
        const val MaxCachedTasks = 128
        val TaskIdPattern = Regex("[a-zA-Z0-9_-]{1,100}")
        val FindingIdPattern = Regex("[a-zA-Z0-9_-]{1,100}")
        val CommitHashPattern = Regex("[a-f0-9]{40,64}")
    }
}
