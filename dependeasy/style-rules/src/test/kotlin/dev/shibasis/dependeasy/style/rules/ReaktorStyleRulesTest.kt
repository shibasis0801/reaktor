package dev.shibasis.dependeasy.style.rules

import dev.detekt.api.Config
import dev.detekt.test.lint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReaktorStyleRulesTest {
    @Test
    fun tooManyStateFlagsCatchesFlagBagsAndAllowsSealedState() {
        val rule = TooManyStateFlags(Config.empty)
        val bad = """
            data class BoardState(
                val loading: Boolean = false,
                val editing: Boolean = false,
                val deleting: Boolean = false,
                val syncing: Boolean = false,
                val offline: Boolean = false,
            )
        """.trimIndent()
        assertEquals(1, rule.lint(bad).size)

        val good = """
            sealed interface Loadable<out T> { data object Loading : Loadable<Nothing> }
            data class BoardState(
                val content: Loadable<List<String>> = Loadable.Loading,
                val notice: String? = null,
            )
        """.trimIndent()
        assertTrue(rule.lint(good).isEmpty())
    }

    @Test
    fun multiStatementLineCatchesSemicolonPackingAndAllowsEnumDelimiter() {
        val rule = MultiStatementLine(Config.empty)
        val bad = """
            fun run() { val a = 1; val b = 2 }
        """.trimIndent()
        assertEquals(1, rule.lint(bad).size)

        val good = """
            enum class Phase {
                Open,
                Closed;
                fun label(): String = name
            }
        """.trimIndent()
        assertTrue(rule.lint(good).isEmpty())
    }

    @Test
    fun stringWhenDispatchCatchesLargeStringLadders() {
        val rule = StringWhenDispatch(Config.empty)
        val bad = """
            fun dispatch(cmd: String) = when (cmd) {
                "a" -> 1
                "b" -> 2
                "c" -> 3
                "d" -> 4
                "e" -> 5
                "f" -> 6
                "g" -> 7
                else -> 0
            }
        """.trimIndent()
        assertEquals(1, rule.lint(bad).size)
    }

    @Test
    fun mixedLayerConcernsCatchesComposableImportingMutex() {
        val rule = MixedLayerConcerns(Config.empty)
        val bad = """
            import kotlinx.coroutines.sync.Mutex
            annotation class Composable
            @Composable
            fun Screen() { Mutex() }
        """.trimIndent()
        assertEquals(1, rule.lint(bad).size)
    }

    @Test
    fun enterpriseNoiseNameCatchesSuffixesAndPrefixes() {
        val rule = EnterpriseNoiseName(Config.empty)
        val bad = """
            class TaskHelper
            class DefaultBoardStore
        """.trimIndent()
        assertEquals(2, rule.lint(bad).size)

        val good = """
            class TaskStore
            class TaskLifecycle
            class KotlinLanguageServer
        """.trimIndent()
        assertTrue(rule.lint(good).isEmpty())
    }

    @Test
    fun suspendRunCatchingFlagsBareRunCatchingInSuspendFunctions() {
        val rule = SuspendRunCatching(Config.empty)
        val bad = """
            suspend fun load() = runCatching { 42 }
        """.trimIndent()
        assertEquals(1, rule.lint(bad).size)

        val good = """
            inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = Result.success(block())
            suspend fun load() = runCatchingCancellable { 42 }
        """.trimIndent()
        assertTrue(rule.lint(good).isEmpty())

        val builderBad = """
            fun start(scope: Any) {
                launch {
                    runCatching { 42 }
                }
            }
        """.trimIndent()
        assertEquals(1, rule.lint(builderBad).size)

        val nestedDedupe = """
            suspend fun outer() {
                coroutineScope {
                    launch { runCatching { 42 } }
                }
            }
        """.trimIndent()
        assertEquals(1, rule.lint(nestedDedupe).size)
    }

    @Test
    fun forbiddenCoroutineApiFlagsGlobalScopeUnconfinedAndRunBlocking() {
        val rule = ForbiddenCoroutineApi(Config.empty)
        val bad = """
            fun start() {
                GlobalScope
                Dispatchers.Unconfined
                runBlocking { }
            }
        """.trimIndent()
        assertEquals(3, rule.lint(bad).size)
    }

    @Test
    fun publicMutableStateFlowFlagsExposedMutableFlowAndAllowsPrivateBacking() {
        val rule = PublicMutableStateFlow(Config.empty)
        val bad = """
            class Holder {
                val state = MutableStateFlow(0)
            }
        """.trimIndent()
        assertEquals(1, rule.lint(bad).size)

        val good = """
            class Holder {
                private val mutableState = MutableStateFlow(0)
            }
        """.trimIndent()
        assertTrue(rule.lint(good).isEmpty())
    }

    @Test
    fun hardcodedHexColorAndThreadSleepAreCaught() {
        val colorRule = HardcodedHexColor(Config.empty)
        assertEquals(1, colorRule.lint("val c = Color(0xFF112233)").size)

        val sleepRule = ThreadSleepInTests(Config.empty)
        assertEquals(1, sleepRule.lint("fun waitForIt() { Thread.sleep(100) }").size)
    }

    @Test
    fun rawStringStateFieldCatchesStringPhasesAndAllowsEnums() {
        val rule = RawStringStateField(Config.empty)
        val bad = """
            data class RunModel(val phase: String, val status: String? = null)
        """.trimIndent()
        assertEquals(2, rule.lint(bad).size)

        val good = """
            enum class RunPhase { Idle, Running }
            data class RunModel(val phase: RunPhase, val title: String)
        """.trimIndent()
        assertTrue(rule.lint(good).isEmpty())
    }

    @Test
    fun redundantPackagePrefixCatchesPackageStutter() {
        val rule = RedundantPackagePrefix(Config.empty)
        val bad = """
            package ai.example.cloudflare.plans
            class CloudflarePlansServer
        """.trimIndent()
        assertEquals(1, rule.lint(bad).size)

        val good = """
            package ai.example.cloudflare.plans
            class PlansServer
        """.trimIndent()
        assertTrue(rule.lint(good).isEmpty())
    }

    @Test
    fun commentCrutchCatchesAsciiBannersAndNumberedNarration() {
        val rule = CommentCrutch(Config.empty)
        val bad = """
            // ==================
            fun run() {
                // 1. Validate input
                val x = 1
                // 2. Save result
                println(x)
            }
        """.trimIndent()
        assertEquals(2, rule.lint(bad).size)

        val good = """
            /** Preserves monotonic ordering across crash replay. */
            fun run() {
                val valid = validate()
                save(valid)
            }
        """.trimIndent()
        assertTrue(rule.lint(good).isEmpty())
    }

    @Test
    fun nonAtomicPersistentWriteFlagsRawStateWritesAndAllowsAppendOrDurable() {
        val rule = NonAtomicPersistentWrite(Config.empty)
        val bad = """
            fun persist(stateFile: File, prefsPath: Path, payload: String) {
                stateFile.writeText(payload)
                Files.writeString(prefsPath, payload)
                File(root, ".reaktor/cache.bin").writeBytes(payload.encodeToByteArray())
            }
        """.trimIndent()
        assertEquals(3, rule.lint(bad).size)

        val good = """
            fun persist(statePath: Path, logPath: Path, payload: String) {
                DurableFiles.replace(statePath, payload, Sync.FileAndDirectory)
                Files.writeString(logPath, payload, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
                Files.write(statePath, payload.encodeToByteArray(), StandardOpenOption.CREATE_NEW)
            }
        """.trimIndent()
        assertTrue(rule.lint(good).isEmpty())
    }
}
