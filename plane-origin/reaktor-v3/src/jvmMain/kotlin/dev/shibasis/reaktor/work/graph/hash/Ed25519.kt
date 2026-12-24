package dev.shibasis.reaktor.work.graph.hash

import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.SignatureException

/** Each call obtains an isolated provider instance so concurrent publications never share signing state. */
fun ed25519Signer(key: PrivateKey): CheckpointSigner = CheckpointSigner { payload ->
    Signature.getInstance("Ed25519").run {
        initSign(key)
        update(payload)
        sign()
    }
}

fun ed25519Trust(keys: Map<String, PublicKey>): CheckpointTrust {
    val trusted = keys.toMap()
    return CheckpointTrust { id, payload, signature ->
        val key = trusted[id] ?: return@CheckpointTrust false
        Signature.getInstance("Ed25519").run {
            initVerify(key)
            update(payload)
            try {
                verify(signature)
            } catch (_: SignatureException) {
                false
            }
        }
    }
}
