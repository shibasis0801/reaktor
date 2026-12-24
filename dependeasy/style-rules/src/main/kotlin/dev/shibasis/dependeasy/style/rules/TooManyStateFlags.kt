package dev.shibasis.dependeasy.style.rules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * Flags implicit boolean flag-bag state machines in state models (>4 booleans) and
 * `@Composable` functions (>4 `remember { mutableStateOf(...) }` calls).
 *
 * Replace with `reaktor-state` (`StateMachine<Enum>`) for control lifecycles and sealed ADTs
 * (`Loadable<T>`, overlays) for UI extended state.
 */
class TooManyStateFlags(config: Config) : Rule(
    config,
    "Replace loose boolean state bags with reaktor-state StateMachine or sealed interface ADTs.",
) {
    private val maxStateBooleans: Int by config(defaultValue = 4)
    private val maxComposableStates: Int by config(defaultValue = 4)

    override fun visitClass(klass: KtClass) {
        super.visitClass(klass)
        val name = klass.name ?: return
        if (STATE_CLASS_SUFFIXES.none { name.endsWith(it) }) return

        val ctorBooleans = klass.primaryConstructorParameters.count { param ->
            param.hasValOrVar() && isBooleanType(param.typeReference?.text)
        }
        val bodyBooleans = klass.getProperties().count { prop ->
            isBooleanType(prop.typeReference?.text)
        }
        val total = ctorBooleans + bodyBooleans
        if (total > maxStateBooleans) {
            report(
                Finding(
                    entity = Entity.atName(klass),
                    message = "$name declares $total Boolean state flags (max $maxStateBooleans). " +
                        "Model control phases with reaktor-state or sealed ADTs.",
                ),
            )
        }
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        val isComposable = function.annotationEntries.any { it.shortName?.asString() == "Composable" }
        if (!isComposable) return

        val stateHolders = function.collectDescendantsOfType<KtCallExpression>().count { call ->
            val callee = call.calleeExpression?.text
            callee == "mutableStateOf" ||
                callee == "mutableIntStateOf" ||
                callee == "mutableLongStateOf" ||
                callee == "mutableFloatStateOf"
        }
        if (stateHolders > maxComposableStates) {
            report(
                Finding(
                    entity = Entity.atName(function),
                    message = "${function.name} holds $stateHolders local mutableStateOf holders (max $maxComposableStates). " +
                        "Hoist state into a StateInteractor with sealed ADTs.",
                ),
            )
        }
    }

    private fun isBooleanType(typeText: String?): Boolean {
        val clean = typeText?.trim() ?: return false
        return clean == "Boolean" || clean == "Boolean?"
    }

    companion object {
        private val STATE_CLASS_SUFFIXES = listOf("State", "UiState", "Model", "ViewState", "Snapshot", "Form")
    }
}

/**
 * Flags stringly-typed lifecycle fields (`phase: String`, `status: String`, `stage: String`, `step: String`).
 *
 * Model control phases with a `reaktor-state` `StateMachine<Enum>` or sealed ADT instead of raw strings.
 */
class RawStringStateField(config: Config) : Rule(
    config,
    "Replace raw String phase/status/stage/step fields with a reaktor-state enum or sealed ADT.",
) {
    override fun visitClass(klass: KtClass) {
        super.visitClass(klass)
        klass.primaryConstructorParameters
            .filter { it.hasValOrVar() }
            .forEach { param ->
                checkField(param.name, param.typeReference?.text, Entity.atName(param))
            }
        klass.getProperties().forEach { prop ->
            checkField(prop.name, prop.typeReference?.text, Entity.atName(prop))
        }
    }

    private fun checkField(name: String?, typeText: String?, entity: Entity) {
        if (name == null || name !in BANNED_STRING_STATE_NAMES) return
        val clean = typeText?.trim() ?: return
        if (clean == "String" || clean == "String?") {
            report(
                Finding(
                    entity = entity,
                    message = "State property '$name: $clean' uses a raw String. " +
                        "Replace it with a reaktor-state StateMachine enum or sealed ADT.",
                ),
            )
        }
    }

    companion object {
        private val BANNED_STRING_STATE_NAMES = setOf(
            "phase",
            "status",
            "stage",
            "step",
            "lifecycle",
            "workflowState",
            "connectionState",
        )
    }
}
