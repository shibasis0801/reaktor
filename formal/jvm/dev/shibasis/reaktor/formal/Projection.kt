package dev.shibasis.reaktor.formal

import java.io.File
import kotlin.test.assertEquals

/** Emit observations before comparing so a failed run leaves the candidate files for review. */
internal class Projection(private val module: String, private val spec: String) {
    private val rows = mutableListOf<String>()
    private val root = File(System.getProperty("formal.root"))
    val output = File(System.getProperty("formal.output"), module).apply { mkdirs() }

    fun observe(action: String, value: Int) = record(action, """"value":$value""")

    fun record(action: String, fields: String, arguments: String = "{}") {
        val prefix = """{"schemaVersion":"reaktor.formal.trace/v1","seq":${rows.size},"module":"$module","""
        val args = if (arguments == "{}") "" else """"args":$arguments,"""
        rows += prefix + """"spec":"$spec","action":"$action","actor":"runtime",${args}"state":{$fields}}"""
    }

    fun compare(vector: List<Int>? = null) {
        val trace = output.resolve("$module.jsonl")
        val values = output.resolve("$module.json")
        trace.writeText(rows.joinToString("\n", postfix = "\n"))
        if (vector != null) {
            values.writeText(vector.toString() + "\n")
            assertEquals(root.resolve("vectors/$module.json").readText(), values.readText(), module)
        }
        assertEquals(root.resolve("traces/$module.jsonl").readText(), trace.readText(), module)
    }
}
