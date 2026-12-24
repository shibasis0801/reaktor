package dev.shibasis.reaktor.conductor.workspace.board

@RequiresOptIn("Shared between reaktor-work-graph and reaktor-conductor; it may change without notice.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CONSTRUCTOR, AnnotationTarget.TYPEALIAS)
annotation class InternalWorkGraphApi
