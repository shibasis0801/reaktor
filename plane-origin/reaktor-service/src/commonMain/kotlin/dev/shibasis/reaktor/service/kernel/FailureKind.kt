package dev.shibasis.reaktor.service.kernel

/** The kind of a failed call, one per `CallFailure` subclass, in the order of the spec's failure-kind codes. */
enum class FailureKind { Rejected, Unavailable, OutcomeUnknown, ContractDrift }
