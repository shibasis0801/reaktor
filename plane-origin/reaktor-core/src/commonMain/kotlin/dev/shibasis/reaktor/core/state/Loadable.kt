package dev.shibasis.reaktor.core.state

/**
 * Explicit asynchronous content phase replacing loose `loading` / `loaded` / `error` flag bags.
 */
sealed interface Loadable<out T> {
    data object Loading : Loadable<Nothing>
    data class Ready<T>(val value: T) : Loadable<T>
    data class Failed(val message: String) : Loadable<Nothing>

    val isLoading: Boolean get() = this is Loading
    val isReady: Boolean get() = this is Ready
    val isFailed: Boolean get() = this is Failed

    fun getOrNull(): T? = (this as? Ready)?.value
}

inline fun <T, R> Loadable<T>.map(transform: (T) -> R): Loadable<R> = when (this) {
    Loadable.Loading -> Loadable.Loading
    is Loadable.Ready -> Loadable.Ready(transform(value))
    is Loadable.Failed -> this
}

/**
 * Tri-state patch value distinguishing an untouched field from an explicit update or clear,
 * replacing paired nullable + `clear*` boolean flags on patch DTOs.
 */
sealed interface FieldUpdate<out T> {
    data object Unchanged : FieldUpdate<Nothing>
    data class Set<T>(val value: T) : FieldUpdate<T>
    data object Clear : FieldUpdate<Nothing>
}

/** Applies this [FieldUpdate] to [current], returning the updated value. */
fun <T> FieldUpdate<T>.applyTo(current: T?): T? = when (this) {
    FieldUpdate.Unchanged -> current
    is FieldUpdate.Set -> value
    FieldUpdate.Clear -> null
}

inline fun <T, R> FieldUpdate<T>.map(transform: (T) -> R): FieldUpdate<R> = when (this) {
    FieldUpdate.Unchanged -> FieldUpdate.Unchanged
    is FieldUpdate.Set -> FieldUpdate.Set(transform(value))
    FieldUpdate.Clear -> FieldUpdate.Clear
}
