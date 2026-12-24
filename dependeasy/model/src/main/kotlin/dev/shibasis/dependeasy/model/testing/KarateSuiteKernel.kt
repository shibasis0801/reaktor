package dev.shibasis.dependeasy.model.testing

import dev.shibasis.dependeasy.model.KernelSpec
import dev.shibasis.dependeasy.model.ProcessExecution
import dev.shibasis.dependeasy.model.ToolRef

object KarateSuiteKernel {
    fun plan(spec: KernelSpec.KarateSuite): ProcessExecution = spec.execution.copy(
        arguments = Karate.run(spec.jar, spec.arguments, spec.tags, spec.report, spec.suites),
        tool = ToolRef("karate", spec.execution.tool.version))
}
