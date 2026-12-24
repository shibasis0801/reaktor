package dev.shibasis.dependeasy.model.testing

import dev.shibasis.dependeasy.model.KernelSpec
import dev.shibasis.dependeasy.model.ProcessExecution

object K6SuiteKernel {
    fun plan(spec: KernelSpec.K6Suite): ProcessExecution = spec.execution.copy(
        arguments = K6.run(spec.summary, spec.arguments, spec.script))
}
