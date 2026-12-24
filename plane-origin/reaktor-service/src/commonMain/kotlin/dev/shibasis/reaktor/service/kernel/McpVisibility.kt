package dev.shibasis.reaktor.service.kernel

/** How an operation appears to agents over MCP, in the order of the spec's visibility codes. */
enum class McpVisibility {
    /** Not listed as a tool. */
    Unlisted,

    /** Listed and callable at will. */
    Callable,

    /** Listed, with a person confirming each call. */
    Confirmed,

    /** The exposure does not admit the operation's effect, so it may not be declared that way. */
    Refused,
}
