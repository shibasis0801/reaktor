package dev.shibasis.reaktor.devtools

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build

/**
 * Dynamically registers a signed-wake [BroadcastReceiver] on Android for dormant
 * [DevToolsMode.ReleaseSafe] agents.
 *
 * Security model (defense-in-depth):
 * 1. Protected by [Manifest.permission.DUMP], which is granted to `adb shell` (UID 2000) and
 *    system components, preventing third-party apps from even delivering the broadcast.
 * 2. Every broadcast MUST carry `ts` (Long epochMillis), `keyId` (String), and `sig` (hex
 *    Ed25519/HMAC signature over `reaktor-devtools-wake-v1|<applicationId>|<ts>`).
 * 3. Signature verification runs via [DevToolsAgent.wakeSigned] against the build's pinned
 *    [AgentPolicy.allowedPublicKeys] within a 60-second clock-skew window.
 *
 * Returns an undo callback that unregisters the receiver cleanly.
 */
fun DevToolsAgent.registerAndroidWakeReceiver(context: Context): () -> Unit {
    if (policy.mode == DevToolsMode.Disabled) return {}
    val appContext = context.applicationContext ?: context
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != DevToolsProtocol.WakeAction) return
            val ts = intent.getLongExtra(ExtraTimestamp, 0L)
            val keyId = intent.getStringExtra(ExtraKeyId).orEmpty()
            val sig = intent.getStringExtra(ExtraSignature).orEmpty()
            val leaseMillis = intent.getLongExtra(ExtraLeaseMillis, policy.maxLeaseMillis)
            if (ts <= 0L || keyId.isBlank() || sig.isBlank()) return
            wakeSigned(ts, keyId, sig, leaseMillis)
        }
    }
    val filter = IntentFilter(DevToolsProtocol.WakeAction)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        appContext.registerReceiver(
            receiver,
            filter,
            Manifest.permission.DUMP,
            null,
            Context.RECEIVER_EXPORTED,
        )
    } else {
        @Suppress("UnspecifiedRegisterReceiverFlag")
        appContext.registerReceiver(receiver, filter, Manifest.permission.DUMP, null)
    }
    return {
        runCatching { appContext.unregisterReceiver(receiver) }
    }
}

private const val ExtraTimestamp = "ts"
private const val ExtraKeyId = "keyId"
private const val ExtraSignature = "sig"
private const val ExtraLeaseMillis = "leaseMillis"
