package dev.shibasis.reaktor.ksp

import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import dev.shibasis.reaktor.ksp.struct.StructKspProcessor

class ReaktorKspProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        StructKspProcessor(environment.codeGenerator, environment.logger)
}
