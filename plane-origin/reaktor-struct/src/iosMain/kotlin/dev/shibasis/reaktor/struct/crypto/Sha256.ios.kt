@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.shibasis.reaktor.struct.crypto

import dev.shibasis.reaktor.struct.spec.StructSpec
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CC_SHA256_CTX
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA256_Final
import platform.CoreCrypto.CC_SHA256_Init
import platform.CoreCrypto.CC_SHA256_Update

private val ZERO_16 = ByteArray(16)

internal actual fun platformSha256(data: ByteArray, off: Int, len: Int): ByteArray = memScoped {
    val ctx = alloc<CC_SHA256_CTX>()
    CC_SHA256_Init(ctx.ptr)
    if (len > 0) {
        data.usePinned { pinned ->
            CC_SHA256_Update(ctx.ptr, pinned.addressOf(off), len.toUInt())
        }
    }
    val out = ByteArray(CC_SHA256_DIGEST_LENGTH)
    out.usePinned { outPinned ->
        CC_SHA256_Final(outPinned.addressOf(0).reinterpret(), ctx.ptr)
    }
    out
}

internal actual fun platformBlockDigest128(image: ByteArray, len: Int): ByteArray = memScoped {
    val ctx = alloc<CC_SHA256_CTX>()
    CC_SHA256_Init(ctx.ptr)
    if (len >= StructSpec.HDR_SIZE_BYTES) {
        image.usePinned { pinned ->
            CC_SHA256_Update(ctx.ptr, pinned.addressOf(0), StructSpec.HDR_OFF_DIGEST.toUInt())
            ZERO_16.usePinned { zeroPinned ->
                CC_SHA256_Update(ctx.ptr, zeroPinned.addressOf(0), 16u)
            }
            if (len > StructSpec.HDR_SIZE_BYTES) {
                CC_SHA256_Update(
                    ctx.ptr,
                    pinned.addressOf(StructSpec.HDR_SIZE_BYTES),
                    (len - StructSpec.HDR_SIZE_BYTES).toUInt(),
                )
            }
        }
    } else if (len > 0) {
        image.usePinned { pinned ->
            CC_SHA256_Update(ctx.ptr, pinned.addressOf(0), len.toUInt())
        }
    }
    val full = ByteArray(CC_SHA256_DIGEST_LENGTH)
    full.usePinned { outPinned ->
        CC_SHA256_Final(outPinned.addressOf(0).reinterpret(), ctx.ptr)
    }
    full.copyOfRange(0, 16)
}
