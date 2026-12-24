package dev.shibasis.reaktor.devtools

import androidx.compose.runtime.staticCompositionLocalOf
import dev.shibasis.reaktor.surface.compose.prototype.LiveLiteralStore
import dev.shibasis.reaktor.surface.compose.prototype.LiveTokenStore
import dev.shibasis.reaktor.surface.compose.target.StudioTarget
import dev.shibasis.reaktor.surface.prototype.LiteralKind
import dev.shibasis.reaktor.surface.prototype.LiveLiteralEntry
import dev.shibasis.reaktor.surface.prototype.PrototypeSession
import dev.shibasis.reaktor.surface.prototype.PrototypeWireCodec
import dev.shibasis.reaktor.surface.prototype.TokenPatch
import dev.shibasis.reaktor.surface.target.OperationOutcome
import dev.shibasis.reaktor.surface.target.TargetOperation
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Ambient rapid-prototyping session mounted by [ReaktorDevTools] in writable debug builds. */
val LocalPrototypeSession = staticCompositionLocalOf<PrototypeSession?> { null }

/**
 * DevTools command bridge enabling live UI prototyping on connected Desktop, Android, and iOS
 * builds with zero overhead in [DevToolsMode.ReleaseSafe] / [DevToolsMode.Disabled].
 *
 * Exposes three DevTools command capabilities when `agent.policy.effectiveWritable`:
 * - `studio.override` (`setField`, `applyVariant`, `clear`) → 0 ms [StudioTarget] live overrides
 * - `studio.literals` (`set`, `patch`, `clear`) → <30 ms [LiveLiteralStore] zero-compile edits
 * - `studio.blueprint` (`mount`, `unmount`) → <50 ms [PrototypeSession] live structural blueprints
 */
object LivePrototypeBridge {
    const val CAPABILITY_OVERRIDE = "studio.override"
    const val CAPABILITY_LITERALS = "studio.literals"
    const val CAPABILITY_BLUEPRINT = "studio.blueprint"
    const val CAPABILITY_TOKENS = "studio.tokens"
    const val CAPABILITY_DEX = "studio.dex"

    fun overrideHandler(target: StudioTarget): CommandHandler = commandHandler(
        CAPABILITY_OVERRIDE,
        "setField",
        "applyVariant",
    ) { command ->
        val elementId = command.arguments["elementId"].orEmpty()
        if (elementId.isBlank()) {
            return@commandHandler AgentCommandResult(command.id, false, "Missing elementId")
        }
        val operation = when (command.action) {
            "setField" -> {
                val field = command.arguments["field"].orEmpty()
                if (field.isBlank()) return@commandHandler AgentCommandResult(command.id, false, "Missing field")
                TargetOperation.SetField(elementId, field, command.arguments["value"])
            }
            "applyVariant" -> {
                val variant = command.arguments["variant"].orEmpty()
                if (variant.isBlank()) return@commandHandler AgentCommandResult(command.id, false, "Missing variant")
                TargetOperation.ApplyVariant(elementId, variant)
            }
            else -> return@commandHandler AgentCommandResult(command.id, false, "Unknown action: ${command.action}")
        }
        when (val outcome = target.perform(operation)) {
            is OperationOutcome.Applied -> AgentCommandResult(command.id, true, "Applied rev ${outcome.revision}")
            is OperationOutcome.Rejected -> AgentCommandResult(command.id, false, outcome.detail)
            is OperationOutcome.Unsupported -> AgentCommandResult(command.id, false, outcome.reason)
            else -> AgentCommandResult(command.id, true, "OK")
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun literalsHandler(): CommandHandler = commandHandler(
        CAPABILITY_LITERALS,
        "set",
        "patch",
        "clear",
    ) { command ->
        when (command.action) {
            "set" -> applySingleLiteral(command)
            "patch" -> {
                val payload = command.arguments["bytesBase64"].orEmpty()
                if (payload.isBlank()) {
                    AgentCommandResult(command.id, false, "Missing bytesBase64")
                } else {
                    val entries = PrototypeWireCodec.decodeLiterals(Base64.decode(payload))
                    LiveLiteralStore.applyEntries(entries)
                    AgentCommandResult(command.id, true, "Applied ${entries.size} live literals")
                }
            }
            "clear" -> {
                val key = command.arguments["key"].orEmpty()
                if (key.isBlank()) LiveLiteralStore.clear() else LiveLiteralStore.remove(key)
                AgentCommandResult(command.id, true, "Cleared live literals")
            }
            else -> AgentCommandResult(command.id, false, "Unknown action: ${command.action}")
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun blueprintHandler(session: PrototypeSession): CommandHandler = commandHandler(
        CAPABILITY_BLUEPRINT,
        "mount",
        "unmount",
    ) { command ->
        when (command.action) {
            "mount" -> {
                val payload = command.arguments["bytesBase64"].orEmpty()
                if (payload.isBlank()) {
                    AgentCommandResult(command.id, false, "Missing bytesBase64")
                } else {
                    val doc = session.mountBinary(Base64.decode(payload))
                    AgentCommandResult(command.id, true, "Mounted ${doc.id}@${doc.revision}")
                }
            }
            "unmount" -> {
                session.unmount()
                AgentCommandResult(command.id, true, "Unmounted prototype blueprint")
            }
            else -> AgentCommandResult(command.id, false, "Unknown action: ${command.action}")
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun tokensHandler(): CommandHandler = commandHandler(
        CAPABILITY_TOKENS,
        "set",
        "patch",
        "clear",
    ) { command ->
        when (command.action) {
            "set" -> applySingleToken(command)
            "patch" -> {
                val payload = command.arguments["bytesBase64"].orEmpty()
                if (payload.isBlank()) {
                    AgentCommandResult(command.id, false, "Missing bytesBase64")
                } else {
                    val patch = PrototypeWireCodec.decodeTokenPatch(Base64.decode(payload))
                    LiveTokenStore.apply(patch)
                    AgentCommandResult(command.id, true, "Applied ${patch.tokens.size} tokens (${patch.themeId}@${patch.revision})")
                }
            }
            "clear" -> {
                LiveTokenStore.clear(command.arguments["themeId"])
                AgentCommandResult(command.id, true, "Cleared live token overrides")
            }
            else -> AgentCommandResult(command.id, false, "Unknown action: ${command.action}")
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun dexHandler(): CommandHandler = commandHandler(
        CAPABILITY_DEX,
        "apply",
        "status",
        "clear",
    ) { command ->
        when (command.action) {
            "apply" -> {
                val payload = command.arguments["dexBase64"].orEmpty()
                if (payload.isBlank()) {
                    AgentCommandResult(command.id, false, "Missing dexBase64")
                } else {
                    val patchId = command.arguments["patchId"]?.takeIf(String::isNotBlank) ?: command.id
                    val classes = command.arguments["classes"]
                        ?.split(',')
                        ?.map(String::trim)
                        ?.filter(String::isNotEmpty)
                        .orEmpty()
                    val entry = command.arguments["entryClass"]?.takeIf(String::isNotBlank)
                    val res = DeltaDexRegistry.apply(
                        DeltaDexPatchRequest(
                            patchId = patchId,
                            dexBytes = Base64.decode(payload),
                            classNames = classes,
                            entryClass = entry,
                        ),
                    )
                    AgentCommandResult(command.id, res.accepted, res.detail)
                }
            }
            "status" -> AgentCommandResult(
                command.id,
                true,
                "rev=${DeltaDexRegistry.currentRevision()} lastPatch=${DeltaDexRegistry.lastPatchId() ?: "none"}",
            )
            "clear" -> {
                DeltaDexRegistry.clear()
                AgentCommandResult(command.id, true, "Cleared delta DEX patch state")
            }
            else -> AgentCommandResult(command.id, false, "Unknown action: ${command.action}")
        }
    }

    private fun applySingleToken(command: AgentCommand): AgentCommandResult {
        val name = command.arguments["name"].orEmpty()
        val value = command.arguments["value"].orEmpty()
        if (name.isBlank()) return AgentCommandResult(command.id, false, "Missing name")
        val themeId = command.arguments["themeId"]?.takeIf(String::isNotBlank) ?: TokenPatch.GLOBAL_THEME
        LiveTokenStore.put(themeId, name, value)
        return AgentCommandResult(command.id, true, "$themeId::$name updated")
    }

    private fun applySingleLiteral(command: AgentCommand): AgentCommandResult {
        val key = command.arguments["key"].orEmpty()
        val kindName = command.arguments["kind"] ?: LiteralKind.StringValue.name
        val value = command.arguments["value"].orEmpty()
        if (key.isBlank()) return AgentCommandResult(command.id, false, "Missing key")
        val kind = LiteralKind.entries.firstOrNull { it.name == kindName }
            ?: return AgentCommandResult(command.id, false, "Unknown literal kind: $kindName")
        LiveLiteralStore.applyEntries(listOf(LiveLiteralEntry(key, kind, value)))
        return AgentCommandResult(command.id, true, "$key updated")
    }
}
