package dev.shibasis.reaktor.devtools

import kotlinx.cinterop.ExperimentalForeignApi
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
import kotlin.experimental.ExperimentalNativeApi
import platform.Foundation.NSDate
import platform.Foundation.NSLog
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIDevice

/**
 * Apple.
 *
 * A simulator shares the host's loopback, so the workbench reaches the agent with no forwarding at
 * all. A physical device needs usbmux forwarding through `idb_companion --forward`; `devicectl`
 * handles discovery and app lifecycle. There are no Android-style abstract sockets on Apple.
 */
@OptIn(ExperimentalNativeApi::class)
private object DarwinPlatformInfo : DevToolsPlatformInfo {
    override val name: String = "Darwin"
    override val osVersion: String =
        UIDevice.currentDevice.systemName + " " + UIDevice.currentDevice.systemVersion
    override val deviceModel: String = UIDevice.currentDevice.model
    override val frameVitalsFidelity: Fidelity = Fidelity.Stream
    override val memoryVitalsFidelity: Fidelity = Fidelity.Stream

    override fun epochMillis(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

    override fun mirrorLog(level: LogLevel, subsystem: String, message: String) {
        NSLog("[%s] %s: %s", level.name, subsystem, message)
    }
}

actual fun devToolsPlatformInfo(): DevToolsPlatformInfo = DarwinPlatformInfo

actual fun devToolsTransport(port: Int): AgentTransport = RelistenOnForeground(TcpAgentTransport(port))

actual fun devToolsTransport(applicationId: String): AgentTransport =
    RelistenOnForeground(TcpAgentTransport(DevToolsProtocol.loopbackPort(applicationId)))

actual fun devToolsTransport(applicationId: String, mode: DevToolsMode): AgentTransport =
    RelistenOnForeground(TcpAgentTransport(DevToolsProtocol.loopbackPort(applicationId)))

private class RelistenOnForeground(private val tcp: TcpAgentTransport) : AgentTransport {
    override val description: String get() = tcp.description

    private var observer: platform.darwin.NSObjectProtocol? = null

    override suspend fun accept(): PeerChannel {
        if (observer == null) {
            observer = NSNotificationCenter.defaultCenter.addObserverForName(
                name = UIApplicationWillEnterForegroundNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ -> tcp.relisten() }
        }
        return tcp.accept()
    }

    override fun close() {
        observer?.let { NSNotificationCenter.defaultCenter.removeObserver(it) }
        observer = null
        tcp.close()
    }
}

private val iosDevToolsZero16 = ByteArray(16)

@OptIn(ExperimentalForeignApi::class)
internal actual fun devToolsBlockDigest128(image: ByteArray): ByteArray = memScoped {
    val ctx = alloc<CC_SHA256_CTX>()
    CC_SHA256_Init(ctx.ptr)
    if (image.size >= DevToolsStructBlock.HDR_SIZE) {
        image.usePinned { pinned ->
            CC_SHA256_Update(ctx.ptr, pinned.addressOf(0), DevToolsStructBlock.HDR_OFF_DIGEST.toUInt())
            iosDevToolsZero16.usePinned { zp ->
                CC_SHA256_Update(ctx.ptr, zp.addressOf(0), 16u)
            }
            if (image.size > DevToolsStructBlock.HDR_SIZE) {
                CC_SHA256_Update(
                    ctx.ptr,
                    pinned.addressOf(DevToolsStructBlock.HDR_SIZE),
                    (image.size - DevToolsStructBlock.HDR_SIZE).toUInt(),
                )
            }
        }
    } else if (image.isNotEmpty()) {
        image.usePinned { pinned ->
            CC_SHA256_Update(ctx.ptr, pinned.addressOf(0), image.size.toUInt())
        }
    }
    val full = ByteArray(CC_SHA256_DIGEST_LENGTH)
    full.usePinned { out ->
        CC_SHA256_Final(out.addressOf(0).reinterpret(), ctx.ptr)
    }
    full.copyOfRange(0, 16)
}
