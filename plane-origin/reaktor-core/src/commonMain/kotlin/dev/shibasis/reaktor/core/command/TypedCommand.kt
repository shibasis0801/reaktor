package dev.shibasis.reaktor.core.command

/**
 * Typed command executable against a domain context [C], replacing raw string command dispatch.
 */
interface TypedCommand<in C, out R> {
    fun execute(context: C): R
}

/**
 * Suspending typed command executable against a domain context [C].
 */
interface SuspendTypedCommand<in C, out R> {
    suspend fun execute(context: C): R
}

/** Dispatches a [TypedCommand] against this context. */
fun <C, R> C.dispatch(command: TypedCommand<C, R>): R = command.execute(this)

/** Dispatches a [SuspendTypedCommand] against this context. */
suspend fun <C, R> C.dispatchSuspend(command: SuspendTypedCommand<C, R>): R = command.execute(this)
