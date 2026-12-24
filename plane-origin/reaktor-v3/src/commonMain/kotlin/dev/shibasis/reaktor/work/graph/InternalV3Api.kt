package dev.shibasis.reaktor.work.graph

@RequiresOptIn("Shared between reaktor-v3 and reaktor-work-graph. This API may change without notice.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CONSTRUCTOR, AnnotationTarget.TYPEALIAS)
annotation class InternalV3Api
