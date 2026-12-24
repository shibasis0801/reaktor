package dev.shibasis.reaktor.work.graph.federation

import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.digest
import dev.shibasis.reaktor.work.graph.hash.CheckpointBinding
import dev.shibasis.reaktor.work.graph.hash.CheckpointSigner
import dev.shibasis.reaktor.work.graph.hash.CheckpointTrust
import dev.shibasis.reaktor.work.graph.hash.Hasher
import dev.shibasis.reaktor.work.graph.hash.JournalFrame
import dev.shibasis.reaktor.work.graph.hash.canonical
import dev.shibasis.reaktor.work.graph.hash.checkSignature
import dev.shibasis.reaktor.work.graph.hash.signature
import dev.shibasis.reaktor.work.graph.privacy.ScopedReadView
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Owner-assigned persistent identifiers, independent of the checkout location, signing key and journal head. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.federation.GraphId")
data class GraphId(val workspace: String, val graph: String) {
    init {
        require(workspace.isNotBlank() && graph.isNotBlank())
    }

    val stream: String
        get() = Hasher.SHA256.digest(WorkGraphJson.encodeToJsonElement(serializer(), this).canonical("graph"))
}

/** Pin an exact publication, including the fork at that revision. A foreign slot never resolves in a local snapshot. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.federation.ForeignCommitment")
data class ForeignCommitment(val source: GraphId, val id: WorkId, val checkpoint: String)

/** The signer binds the inclusion root and intended reader to the same replayed state and journal frame. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.federation.CommitmentCheckpoint")
data class CommitmentCheckpoint(
    val binding: CheckpointBinding,
    val destination: GraphId,
    val size: Int,
    val root: String,
) {
    internal fun payload(): ByteArray =
        WorkGraphJson.encodeToJsonElement(serializer(), this).canonical("commitment-checkpoint")

    fun digest(): String = Hasher.SHA256.digest(payload())
}

/** Only the selected row crosses the boundary. All identities inside its terms remain relative to the source. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.federation.CommitmentProof")
data class CommitmentProof(
    val reference: ForeignCommitment,
    val checkpoint: CommitmentCheckpoint,
    val signature: String,
    val commitment: Commits,
    val path: InclusionPath,
) {
    /** Supply the retained reference, local graph, authorized source key and publication floor independently. */
    fun verify(
        expected: ForeignCommitment,
        destination: GraphId,
        keyId: String,
        minimumRevision: Long,
        trust: CheckpointTrust,
    ): Commits {
        require(minimumRevision >= 0 && keyId.isNotBlank())
        val binding = checkpoint.binding
        check(reference == expected && binding.stream == expected.source.stream) { "Wrong foreign reference" }
        check(destination != expected.source && checkpoint.destination == destination) { "Wrong destination graph" }
        check(binding.keyId == keyId) { "Wrong checkpoint key" }
        check(binding.frame.publication >= minimumRevision) { "Stale checkpoint" }
        val payload = checkpoint.payload()
        check(Hasher.SHA256.digest(payload) == expected.checkpoint) { "Wrong commitment checkpoint" }
        trust.checkSignature(keyId, payload, signature)
        val detached = WorkGraphJson.decodeFromString(
            Commits.serializer(),
            WorkGraphJson.encodeToString(Commits.serializer(), commitment),
        )
        path.verify(expected.id, detached, checkpoint)
        return detached
    }
}

/** The trusted publisher retains the tree and rechecks the recipient's live read grant on every disclosure. */
class CommitmentPublication internal constructor(
    private val source: GraphId,
    private val checkpoint: CommitmentCheckpoint,
    private val signature: String,
    private val tree: CommitmentTree,
) {
    fun prove(id: WorkId, reader: ScopedReadView): CommitmentProof {
        val frame = checkpoint.binding.frame
        val value = reader.readAt(id, frame.publication, frame.head) as? Commits
            ?: error("No readable commitment at the signed publication")
        val reference = ForeignCommitment(source, id, checkpoint.digest())
        return CommitmentProof(reference, checkpoint, signature, value, tree.path(id, value))
    }
}

/** The graph owner supplies the trusted base and binds the signer's identity to the source. */
fun JournalFrame.federate(
    base: Snapshot,
    source: GraphId,
    destination: GraphId,
    keyId: String,
    signer: CheckpointSigner,
): CommitmentPublication {
    require(source != destination && keyId.isNotBlank())
    val snapshot = replay(base)
    val tree = CommitmentTree(snapshot)
    val binding = CheckpointBinding(source.stream, keyId, root, snapshot.digest())
    val checkpoint = CommitmentCheckpoint(binding, destination, tree.size, tree.root)
    return CommitmentPublication(source, checkpoint, signer.signature(checkpoint.payload()), tree)
}
