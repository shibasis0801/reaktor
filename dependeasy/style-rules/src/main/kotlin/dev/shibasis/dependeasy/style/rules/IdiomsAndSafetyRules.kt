package dev.shibasis.dependeasy.style.rules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtReferenceExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.isPrivate
import org.jetbrains.kotlin.psi.psiUtil.isProtected

/**
 * Flags bare `runCatching` inside `suspend` functions or coroutine builder lambdas (`launch`, `async`,
 * `promise`, `withContext`, `coroutineScope`, `supervisorScope`, `flow`, `LaunchedEffect`), which
 * silently swallows `CancellationException`. Use `runCatchingCancellable` from `reaktor-core` instead.
 */
class SuspendRunCatching(config: Config) : Rule(
    config,
    "Use runCatchingCancellable inside suspend functions and coroutine builders so CancellationException is never swallowed.",
) {
    private val reportedOffsets = HashSet<Int>()

    override fun visitKtFile(file: KtFile) {
        reportedOffsets.clear()
        super.visitKtFile(file)
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        if (!function.hasModifier(KtTokens.SUSPEND_KEYWORD)) return
        reportBareRunCatching(function, "suspend fun '${function.name}'")
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        val callee = expression.calleeExpression?.text ?: return
        if (callee !in COROUTINE_BUILDERS) return
        val lambdas = expression.lambdaArguments
        for (lambda in lambdas) {
            reportBareRunCatching(lambda, "coroutine builder '$callee'")
        }
    }

    private fun reportBareRunCatching(root: org.jetbrains.kotlin.psi.KtElement, context: String) {
        for (call in root.collectDescendantsOfType<KtCallExpression>()) {
            if (call.calleeExpression?.text == "runCatching" && reportedOffsets.add(call.textOffset)) {
                report(
                    Finding(
                        entity = Entity.from(call),
                        message = "Bare runCatching inside $context swallows CancellationException. " +
                            "Use runCatchingCancellable instead.",
                    ),
                )
            }
        }
    }

    companion object {
        private val COROUTINE_BUILDERS = setOf(
            "launch",
            "async",
            "promise",
            "withContext",
            "coroutineScope",
            "supervisorScope",
            "flow",
            "channelFlow",
            "produce",
            "LaunchedEffect",
            "produceState",
            "launchWhenWired",
        )
    }
}

/**
 * Flags `GlobalScope`, `Dispatchers.Unconfined`, and `runBlocking` in production source sets.
 */
class ForbiddenCoroutineApi(config: Config) : Rule(
    config,
    "Avoid GlobalScope, Dispatchers.Unconfined, and runBlocking in production code.",
) {
    override fun visitKtFile(file: KtFile) {
        if (isTestSourcePath(file.virtualFilePath)) return
        super.visitKtFile(file)
    }

    override fun visitReferenceExpression(expression: KtReferenceExpression) {
        super.visitReferenceExpression(expression)
        if (expression.text == "GlobalScope") {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "GlobalScope leaks coroutines outside structured graph lifecycles. Use a Graph or ActorNode scope.",
                ),
            )
        }
    }

    override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
        super.visitDotQualifiedExpression(expression)
        if (expression.text == "Dispatchers.Unconfined") {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "Dispatchers.Unconfined breaks thread confinement and actor ordering.",
                ),
            )
        }
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        if (expression.calleeExpression?.text == "runBlocking") {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "runBlocking risks thread-pool starvation and UI deadlocks in production code.",
                ),
            )
        }
    }
}

/**
 * Flags non-private `MutableStateFlow` / `MutableSharedFlow` properties.
 * Expose read-only `StateFlow` / `SharedFlow` or inherit `StateInteractor`.
 */
class PublicMutableStateFlow(config: Config) : Rule(
    config,
    "Keep MutableStateFlow and MutableSharedFlow private; expose read-only StateFlow/SharedFlow.",
) {
    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        if (property.isLocal || property.isPrivate() || property.isProtected()) return
        val typeText = property.typeReference?.text.orEmpty()
        val initText = property.initializer?.text.orEmpty()
        val isMutableFlow = typeText.startsWith("MutableStateFlow") ||
            typeText.startsWith("MutableSharedFlow") ||
            initText.startsWith("MutableStateFlow") ||
            initText.startsWith("MutableSharedFlow")
        if (isMutableFlow) {
            report(
                Finding(
                    entity = Entity.atName(property),
                    message = "Property '${property.name}' exposes mutable flow publicly. " +
                        "Keep the backing field private and expose asStateFlow()/asSharedFlow().",
                ),
            )
        }
    }
}

/**
 * Flags hardcoded `Color(0x...)` literals outside token, theme, or palette definition files.
 */
class HardcodedHexColor(config: Config) : Rule(
    config,
    "Read colors from design tokens (MachineSignal / Surface theme) rather than hardcoded Color(0x...) literals.",
) {
    override fun visitKtFile(file: KtFile) {
        val fileName = file.name
        if (TOKEN_FILE_MARKERS.any { fileName.contains(it, ignoreCase = true) }) return
        super.visitKtFile(file)
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        super.visitCallExpression(expression)
        if (expression.calleeExpression?.text != "Color") return
        val firstArg = expression.valueArguments.firstOrNull()?.text?.trim().orEmpty()
        if (firstArg.startsWith("0x", ignoreCase = true)) {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "Hardcoded hex color '$firstArg' outside token/theme files. Use theme tokens instead.",
                ),
            )
        }
    }

    companion object {
        private val TOKEN_FILE_MARKERS = listOf("Color", "Theme", "Token", "Palette", "MachineSignal")
    }
}

/**
 * Flags `Thread.sleep(...)` in tests; use `StandardTestDispatcher` and virtual-clock `advanceTimeBy`.
 */
class ThreadSleepInTests(config: Config) : Rule(
    config,
    "Use virtual-clock coroutines (StandardTestDispatcher / advanceTimeBy) instead of Thread.sleep in tests.",
) {
    override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
        super.visitDotQualifiedExpression(expression)
        val receiver = expression.receiverExpression.text
        val selector = (expression.selectorExpression as? KtCallExpression)?.calleeExpression?.text
        if (receiver == "Thread" && selector == "sleep") {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "Avoid Thread.sleep; use deterministic virtual clocks (StandardTestDispatcher / advanceTimeBy).",
                ),
            )
        }
    }
}

/**
 * Flags raw non-atomic writes (`File.writeText`, `File.writeBytes`, `Files.writeString`, `Files.write`)
 * targeting persistent state, config, cache, store, preference, layout, or trust paths.
 * Use `DurableFiles.replace(..., Sync.FileAndDirectory)` from `reaktor-io` instead.
 */
class NonAtomicPersistentWrite(config: Config) : Rule(
    config,
    "Use DurableFiles.replace(..., Sync.FileAndDirectory) for persistent state/config/cache writes.",
) {
    override fun visitKtFile(file: KtFile) {
        if (isTestSourcePath(file.virtualFilePath)) return
        if (file.name == "DurableFiles.kt") return
        super.visitKtFile(file)
    }

    override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
        super.visitDotQualifiedExpression(expression)
        val call = expression.selectorExpression as? KtCallExpression ?: return
        val callee = call.calleeExpression?.text ?: return
        val receiver = expression.receiverExpression.text
        val targetText = when {
            callee == "writeText" || callee == "writeBytes" -> receiver
            isFilesReceiver(receiver) && (callee == "writeString" || callee == "write") ->
                call.valueArguments.firstOrNull()?.text.orEmpty()
            else -> return
        }
        val argsText = call.valueArguments.joinToString(",") { it.text }
        if (argsText.contains("APPEND") || argsText.contains("CREATE_NEW")) return
        if (!targetsPersistentState(targetText)) return
        report(
            Finding(
                entity = Entity.from(expression),
                message = "Raw non-atomic $callee on persistent target '$targetText'. " +
                    "Use DurableFiles.replace(..., Sync.FileAndDirectory) instead.",
            ),
        )
    }

    private fun isFilesReceiver(receiver: String): Boolean =
        receiver == "Files" || receiver.endsWith(".Files")

    private fun targetsPersistentState(target: String): Boolean {
        val lowered = target.lowercase()
        return PERSISTENT_MARKERS.any { marker -> lowered.contains(marker) }
    }

    companion object {
        private val PERSISTENT_MARKERS = listOf(
            ".reaktor",
            "state",
            "config",
            "cache",
            "store",
            "prefs",
            "preferences",
            "layout",
            "ledger",
            "paired",
            "trust",
            "settings",
            "history",
            "controlplane",
            "window",
        )
    }
}

internal fun isTestSourcePath(path: String): Boolean {
    val normalized = path.replace('\\', '/')
    return normalized.contains("/src/test/") ||
        normalized.contains("/src/commonTest/") ||
        normalized.contains("/src/jvmTest/") ||
        normalized.contains("/src/jsTest/") ||
        normalized.contains("/src/androidUnitTest/") ||
        normalized.contains("/src/iosTest/")
}
