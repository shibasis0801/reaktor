package dev.shibasis.reaktor.tooling.operation

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.jvm.JvmInline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@Serializable
private enum class BuildMode { Fast, Thorough }

@Serializable
@JvmInline
private value class TaskName(val value: String)

@Serializable
private data class BuildRequest(
    @Subject @Describe("The Gradle task to run") val task: TaskName,
    @Schema(minimum = 1, maximum = 8) val attempts: Int = 3,
    @Schema(itemsDescription = "A module path") val modules: List<String> = emptyList(),
    @Schema(openItems = true) val rows: List<JsonObject> = emptyList(),
    val timeouts: Map<String, Long> = emptyMap(),
    val note: String? = null,
    @Schema(minimum = 0) val budget: Long? = null,
    @Schema(nullable = false) val label: String? = null,
    val mode: BuildMode = BuildMode.Fast,
    val options: JsonObject = JsonObject(emptyMap()),
    val extras: JsonArray = JsonArray(emptyList()),
    val payload: JsonElement? = null,
    val ratio: Double = 1.0,
    val dryRun: Boolean = false,
)

@Serializable
private data class Folder(val name: String, val children: List<Folder> = emptyList())

@Serializable
private sealed class Step {
    @Serializable
    @SerialName("compile")
    data class Compile(val module: String) : Step()

    @Serializable
    @SerialName("run")
    data class Run(val module: String, val filter: String? = null) : Step()
}

@Serializable
private data class Flags(val verbose: Boolean = false)

@Serializable
@Schema(emptyRequired = true)
@Describe("Nothing has to be set")
private data class Defaults(val verbose: Boolean = false)

class OperationSchemaTest {
    private fun json(text: String) = Json.parseToJsonElement(text)

    @Test
    fun eachPropertyIsDescribedByItsTypeAndAnnotations() {
        assertEquals(
            json(
                """
                {"type": "object",
                 "properties": {
                   "task": {"type": "string", "description": "The Gradle task to run"},
                   "attempts": {"type": "integer", "minimum": 1, "maximum": 8},
                   "modules": {"type": "array", "items": {"type": "string", "description": "A module path"}},
                   "rows": {"type": "array", "items": {"type": "object", "additionalProperties": true}},
                   "timeouts": {"type": "object", "additionalProperties": {"type": "integer"}},
                   "note": {"type": ["string", "null"]},
                   "budget": {"type": ["integer", "null"], "minimum": 0},
                   "label": {"type": "string"},
                   "mode": {"type": "string", "enum": ["Fast", "Thorough"]},
                   "options": {"type": "object"},
                   "extras": {"type": "array"},
                   "payload": {},
                   "ratio": {"type": "number"},
                   "dryRun": {"type": "boolean"}},
                 "required": ["task"],
                 "additionalProperties": false}
                """
            ),
            BuildRequest.serializer().descriptor.jsonSchema(),
        )
    }

    @Test
    fun aTypeThatContainsItselfStopsAtAPlainObject() {
        assertEquals(
            json(
                """
                {"type": "object",
                 "properties": {"name": {"type": "string"}, "children": {"type": "array", "items": {"type": "object"}}},
                 "required": ["name"],
                 "additionalProperties": false}
                """
            ),
            Folder.serializer().descriptor.jsonSchema(),
        )
    }

    @Test
    fun aSealedTypeIsOneOfItsVariantsTaggedByType() {
        val schema = Step.serializer().descriptor.jsonSchema()
        assertEquals(setOf("oneOf"), schema.keys)
        assertEquals(
            setOf(
                json(
                    """
                    {"type": "object",
                     "properties": {"type": {"const": "compile"}, "module": {"type": "string"}},
                     "required": ["type", "module"],
                     "additionalProperties": false}
                    """
                ),
                json(
                    """
                    {"type": "object",
                     "properties": {"type": {"const": "run"}, "module": {"type": "string"},
                                    "filter": {"type": ["string", "null"]}},
                     "required": ["type", "module"],
                     "additionalProperties": false}
                    """
                ),
            ),
            (schema.getValue("oneOf") as JsonArray).toSet(),
        )
    }

    @Test
    fun requiredIsLeftOutWhenNothingIsRequiredUnlessTheClassAsksForIt() {
        assertEquals(
            json(
                """
                {"type": "object", "properties": {"verbose": {"type": "boolean"}}, "additionalProperties": false}
                """,
            ),
            Flags.serializer().descriptor.jsonSchema(),
        )
        assertEquals(
            json(
                """
                {"type": "object",
                 "properties": {"verbose": {"type": "boolean"}},
                 "required": [],
                 "additionalProperties": false,
                 "description": "Nothing has to be set"}
                """
            ),
            Defaults.serializer().descriptor.jsonSchema(),
        )
    }

    @Test
    fun theSubjectIsThePropertyMarkedSubject() {
        assertEquals("task", BuildRequest.serializer().descriptor.subject())
        assertNull(Folder.serializer().descriptor.subject())
    }
}
