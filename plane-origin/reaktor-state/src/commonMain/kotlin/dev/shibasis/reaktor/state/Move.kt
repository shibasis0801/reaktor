package dev.shibasis.reaktor.state

import kotlin.properties.PropertyDelegateProvider
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KProperty

/**
 * A named transition trigger belonging to a [StateMachine].
 *
 * Moves are pure data — they carry no guard lambdas or side-effect callbacks.
 */
sealed interface Move<S : Enum<S>> {
    val index: Int
    val name: String
    val afterMillis: Double
    val isTimed: Boolean get() = !afterMillis.isNaN()

    /** A deterministic move with at most one target state per source state. */
    class To<S : Enum<S>> internal constructor(
        override val index: Int,
        override val name: String,
        override val afterMillis: Double,
    ) : Move<S> {
        override fun toString(): String = "Move.To($name#$index)"
    }

    /** A branching move whose target is selected by the host or a stored query from an allowed set. */
    class Choice<S : Enum<S>> internal constructor(
        override val index: Int,
        override val name: String,
        override val afterMillis: Double,
    ) : Move<S> {
        override fun toString(): String = "Move.Choice($name#$index)"
    }
}

/** Property delegate that binds a [Move]'s name to its Kotlin property name on declaration. */
class MoveDelegate<S : Enum<S>, M : Move<S>> internal constructor(
    private val register: (String) -> M,
) : PropertyDelegateProvider<StateMachine<S>, ReadOnlyProperty<StateMachine<S>, M>> {
    override fun provideDelegate(
        thisRef: StateMachine<S>,
        property: KProperty<*>,
    ): ReadOnlyProperty<StateMachine<S>, M> {
        val move = register(property.name)
        return ReadOnlyProperty { _, _ -> move }
    }
}
