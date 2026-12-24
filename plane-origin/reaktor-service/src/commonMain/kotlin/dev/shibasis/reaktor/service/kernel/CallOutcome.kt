package dev.shibasis.reaktor.service.kernel

/** What a call's status comes to, in the order of the spec's outcome codes. */
enum class CallOutcome {
    /** Answered with a 2xx status. */
    Success,

    /** Answered with a 4xx status that is not a refusal: the request itself was wrong. */
    Rejection,

    /** Refused for now with 408, 429, 501 or 503 rather than answered. */
    Failure,

    /** Any other status, after which nobody knows whether the operation ran. */
    Unknown,
}
