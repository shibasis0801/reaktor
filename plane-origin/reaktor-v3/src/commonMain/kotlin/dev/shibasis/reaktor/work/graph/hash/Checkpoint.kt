@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.hash

import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.SnapshotImage
import dev.shibasis.reaktor.work.graph.WorkGraphJson
import dev.shibasis.reaktor.work.graph.digest
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

/** The caller owns keys and trust policy. No signing key or self-asserted public key travels with an image. */
fun interface CheckpointSigner {
    fun sign(payload: ByteArray): ByteArray
}

fun interface CheckpointTrust {
    fun verify(keyId: String, payload: ByteArray, signature: ByteArray): Boolean
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.hash.CheckpointBinding")
data class CheckpointBinding(val stream: String, val keyId: String, val frame: FrameRoot, val state: String) {
    internal fun payload(): ByteArray =
        WorkGraphJson.encodeToJsonElement(serializer(), this).canonical("checkpoint")
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.hash.SignedCheckpoint")
data class SignedCheckpoint(val binding: CheckpointBinding, val image: SnapshotImage, val signature: String) {
    /** Pin the stream and the oldest acceptable publication independently of the supplied checkpoint. */
    fun restore(stream: String, trust: CheckpointTrust, minimumRevision: Long = 0): Snapshot {
        val frame = binding.frame
        check(binding.stream == stream && frame.publication >= minimumRevision) { "Wrong stream or stale checkpoint" }
        trust.checkSignature(binding.keyId, binding.payload(), signature)
        check(
            frame.publication == image.revision && frame.last == image.sequence && frame.head == image.journalDigest,
        ) { "Checkpoint does not end at the signed frame" }
        check(image.root() == binding.state) { "Checkpoint image digest mismatch" }
        return Snapshot.of(image).also { check(it.digest() == binding.state) { "Lossy checkpoint" } }
    }
}

/** Sign only a state reconstructed from a complete, verified publication and its trusted base. */
fun JournalFrame.checkpoint(
    base: Snapshot,
    stream: String,
    keyId: String,
    signer: CheckpointSigner,
): SignedCheckpoint {
    require(stream.isNotBlank() && keyId.isNotBlank())
    val image = replay(base).image()
    val binding = CheckpointBinding(stream, keyId, root, image.root())
    return SignedCheckpoint(binding, image, signer.signature(binding.payload()))
}

internal fun CheckpointSigner.signature(payload: ByteArray): String {
    val bytes = sign(payload).toByteString()
    check(bytes.size > 0) { "Empty checkpoint signature" }
    return bytes.base64()
}

internal fun CheckpointTrust.checkSignature(keyId: String, payload: ByteArray, signature: String) {
    val bytes = checkNotNull(signature.decodeBase64()) { "Malformed checkpoint signature" }
    check(bytes.size > 0 && signature == bytes.base64() && verify(keyId, payload, bytes.toByteArray())) {
        "Untrusted checkpoint signature"
    }
}
