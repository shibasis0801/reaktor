package dev.shibasis.reaktor.core.framework

@JsName("WeakRef")
private external class NativeWeakRef(target: Any) {
    fun deref(): Any?
}

private val weakRefsSupported: Boolean = js("typeof WeakRef === 'function'")

/** Only objects and functions can be held weakly; any other value is kept strongly by [WeakRef]. */
private val weaklyReferable = setOf("object", "function")

private fun nativeWeakRefOrNull(target: Any?): NativeWeakRef? =
    if (target != null && weakRefsSupported && jsTypeOf(target) in weaklyReferable) NativeWeakRef(target) else null

actual class WeakRef<T> actual constructor(referred: T) {
    private val nativeRef: NativeWeakRef? = nativeWeakRefOrNull(referred)
    private val fallbackRef: T? = if (nativeRef == null) referred else null

    actual fun get(): T? {
        val native = nativeRef ?: return fallbackRef
        return native.deref()?.unsafeCast<T>()
    }
}

actual class AtomicInt actual constructor(value: Int) {
    private var data = value
    actual fun getAndIncrement(): Int {
        val result = data
        data += 1
        return result
    }
}
