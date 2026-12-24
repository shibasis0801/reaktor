package dev.shibasis.reaktor.compiler.plugin

internal val diagnosticHeader = """
    package demo
    import dev.shibasis.reaktor.struct.Struct
    import dev.shibasis.reaktor.struct.Tag
    import dev.shibasis.reaktor.service.contract.Service
    import dev.shibasis.reaktor.service.contract.Effect
    import dev.shibasis.reaktor.service.contract.McpExposure
    import dev.shibasis.reaktor.service.contract.mcp
    import dev.shibasis.reaktor.portgraph.port.ConsumerPort
    import dev.shibasis.reaktor.portgraph.port.PortCapability
    const val NUMBER = 3
    enum class Negative { @Tag(-1) A }
    enum class Same { @Tag(NUMBER) A, @Tag(3) B }
    const val BROKEN = "/bad/{"
    val risk = Effect.Destructive
""".trimIndent() + "\n"

internal val negativeFixtures = listOf(
    "class Shadow(raw: Int) : Struct { val raw = raw }" to "must be declared as val or var",
    "class Star(val values: List<*>) : Struct" to "unsupported wire type",
    "class BadMap(val items: Map<String, Int?>) : Struct" to "unsupported wire type",
    "class Loop(val link: Loop) : Struct" to "Non-nullable Struct cycle",
    "class Tagged(val value: Negative) : Struct" to "negative @Tag",
    "class Duplicate(val value: Same) : Struct" to "duplicate @Tag(3)",
    "class Read(val port: ConsumerPort<Int>) : PortCapability { val n = port.impl }" to "inside init",
    "class Check(val port: ConsumerPort<Int>) : PortCapability { init { port.isConnected() } }" to "inside init",
    """class Path : Service("p") { val bad = get(path = BROKEN) }""" to "Invalid Service route",
    """class Repeat : Service("r") { val bad = get("/{id}/{id}") }""" to "Invalid Service route",
    """class Unsafe : Service("u") { val x = post("/", risk) mcp McpExposure.Act }""" to "Effect.Destructive",
    """class Missing : Service("m") { val x = post("/") mcp McpExposure.Read }""" to "Effect.UnknownRemoteEffect",
)
