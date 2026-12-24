package dev.shibasis.reaktor.core.backend

import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle

/** The exported functions of one loaded kernel library, bound as Panama FFM downcall handles. */
class NativeSymbols internal constructor(private val lookup: SymbolLookup) {
    /**
     * Binds the function [name]. A [critical] call skips the thread-state transition and may take heap
     * segments such as `MemorySegment.ofArray(IntArray(1))`, so it suits short queries that never block or
     * call back into the JVM, such as table lookups writing one answer.
     */
    fun function(name: String, descriptor: FunctionDescriptor, critical: Boolean = false): MethodHandle {
        val address = lookup.find(name).orElseThrow { IllegalStateException("The library exports no $name") }
        val linker = Linker.nativeLinker()
        return if (critical) {
            linker.downcallHandle(address, descriptor, Linker.Option.critical(true))
        } else {
            linker.downcallHandle(address, descriptor)
        }
    }

    internal fun matches(library: NativeLibrary): Boolean {
        val abi = function("${library.symbolPrefix}_abi_version", FunctionDescriptor.of(JAVA_INT))
        val spec = function("${library.symbolPrefix}_spec_fingerprint", FunctionDescriptor.of(JAVA_LONG))
        return abi.invokeExact() as Int == library.abiVersion && spec.invokeExact() as Long == library.specFingerprint
    }
}
