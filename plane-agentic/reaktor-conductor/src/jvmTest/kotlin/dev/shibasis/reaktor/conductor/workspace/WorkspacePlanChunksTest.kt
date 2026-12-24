package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ProviderCapability
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorkspaceJson
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceConnection
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WorkspacePlanChunksTest {
    private val thread = "claude:chunk-fixture"
    private val person = BoardActor(BoardActorKind.Person, "Fixture person")

    @Test fun theLargeOwnerDocumentFitsOnTheWireAndKeepsEverySerializedField() = fixture(itemCount = 1_633) { owner, root ->
        val expected = fullPlan(owner)
        val bytes = expected.toString().encodeToByteArray()
        assertTrue(bytes.size > 2_000_000)
        val received = ByteArrayOutputStream()
        HttpClient.newHttpClient().use { http ->
            val plan = readOwnerWorkPlan(thread) { operation, arguments ->
                assertEquals(WorkspacePlanChunkOperation, operation)
                val reply = send(http, owner, root.toFile().canonicalPath, arguments)
                assertEquals(200, reply.statusCode())
                assertTrue(reply.body().size < 400_000)
                val data = AgentWorkspaceJson.parseToJsonElement(reply.body().decodeToString()).jsonObject.getValue("data")
                val page = AgentWorkspaceJson.decodeFromJsonElement(WorkspacePlanChunk.serializer(), data)
                assertEquals(owner.incarnation, page.incarnation)
                received.write(Base64.getDecoder().decode(page.chunk))
                data
            }
            assertContentEquals(bytes, received.toByteArray())
            assertEquals(1_633, plan.items.size)
            assertEquals("item-1632", plan.order.first())
            assertEquals("unused", plan.seats.single().id)
            assertEquals("Fixture history", plan.changes.single().summary.single())
            assertEquals("# Fixture document é", plan.documentText)
        }
    }

    @Test fun aNewRevisionRestartsFromZeroInsteadOfMixingChunks() = fixture(itemCount = 200) { owner, _ ->
        val original = fullPlan(owner)
        val offsets = mutableListOf<Int>()
        val revised = readOwnerWorkPlan(thread) { operation, args ->
            offsets.add(args.getValue("offset").jsonPrimitive.int)
            if (offsets.size == 2) owner.call("agent_plan_write", buildJsonObject {
                put("thread", thread)
                put("title", "Revised fixture")
                put("base", original.getValue("revision"))
                put("ops", JsonArray(emptyList()))
                put("by", AgentWorkspaceJson.encodeToJsonElement(BoardActor.serializer(), person))
            })
            owner.call(operation, args)
        }
        assertEquals(listOf(0, 262_144, 0), offsets.take(3))
        assertEquals("Revised fixture", revised.title)
        assertEquals(2L, revised.revision)
        assertEquals(AgentWorkspaceJson.decodeFromJsonElement(WorkPlan.serializer(), fullPlan(owner)), revised)
    }

    @Test fun aNewWorkspaceOwnerRestartsEvenWithTheSameRevision() = fixture(itemCount = 200) { first, root ->
        val expected = fullPlan(first)
        val incarnation = first.incarnation
        val offsets = mutableListOf<Int>()
        attach(root, first.discoveryFile.parent, allowStart = false).use { client ->
            var current: AgentWorkspaceConnection? = null
            try {
                val plan = readOwnerWorkPlan(thread) { operation, args ->
                    offsets.add(args.getValue("offset").jsonPrimitive.int)
                    if (offsets.size == 2) {
                        first.close()
                        val next = attach(root, first.discoveryFile.parent)
                        current = next
                        assertNotEquals(incarnation, next.incarnation)
                    }
                    client.call(operation, args)
                }
                assertEquals(listOf(0, 262_144, 0), offsets.take(3))
                assertEquals(AgentWorkspaceJson.decodeFromJsonElement(WorkPlan.serializer(), expected), plan)
            } finally {
                current?.close()
            }
        }
    }

    @Test fun aModifiedChunkIsRefusedEvenWhenAllHeadersMatch() = fixture(itemCount = 1) { owner, _ ->
        val failure = assertFailsWith<IllegalStateException> {
            readOwnerWorkPlan(thread) { operation, args ->
                val reply = owner.call(operation, args).jsonObject
                val chunk = Base64.getDecoder().decode(reply.getValue("chunk").jsonPrimitive.content)
                val start = chunk.decodeToString().indexOf("Chunk fixture")
                check(start >= 0)
                chunk[start] = 'D'.code.toByte()
                JsonObject(reply + ("chunk" to JsonPrimitive(Base64.getEncoder().encodeToString(chunk))))
            }
        }
        assertEquals("The plan document failed SHA-256 verification", failure.message)
    }

    @Test fun theFullDocumentRequiresTheAuthenticatedWorkspaceOwnerSurface() = fixture(itemCount = 1) { owner, root ->
        val args = buildJsonObject { put("thread", thread) }
        HttpClient.newHttpClient().use { http ->
            assertEquals(401, send(http, owner, root.toFile().canonicalPath, args, authorized = false).statusCode())
            assertEquals(400, send(http, owner, root.resolve("other-workspace").toString(), args).statusCode())
        }
        val response = requireNotNull(owner.exchange(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            put("params", buildJsonObject {
                put("name", WorkspacePlanChunkOperation)
                put("arguments", args)
            })
        }.toString())).jsonObject
        assertTrue(response.containsKey("error") ||
            response["result"]?.jsonObject?.get("isError") == JsonPrimitive(true))
    }

    private suspend fun fullPlan(owner: AgentWorkspaceConnection): JsonObject =
        owner.call("agent_plan_read", buildJsonObject { put("thread", thread); put("history", true) })
            .jsonObject.getValue("plan").jsonObject

    private fun fixture(itemCount: Int, test: suspend (AgentWorkspaceConnection, Path) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("workspace-plan-chunks")
        try {
            val directory = root.resolve("state")
            val plan = WorkPlan(thread, "Chunk fixture", items = List(itemCount) { index ->
                PlanItem("item-$index", "Item $index", detail = "Fixture é 🧪 ".repeat(122), createdAt = index.toLong())
            }, seats = listOf(PlanSeat("unused", "fixture", emptyList(), person, 1)),
                revision = 1, order = List(itemCount) { "item-${itemCount - it - 1}" },
                changes = listOf(PlanChange(1, 1, person, listOf("Fixture history"))),
                createdBy = person, createdAt = 1, updatedAt = 1, documentPath = "plans/work.md")
            Files.createDirectories(root.resolve("plans"))
            Files.writeString(root.resolve("plans/work.md"), "# Fixture document é")
            val legacy = Files.createDirectories(directory.resolve("plans")).resolve("claude-chunk-fixture.json")
            Files.writeString(legacy, AgentWorkspaceJson.encodeToString(WorkPlan.serializer(), plan))
            attach(root, directory).use { test(it, root) }
        } finally {
            root.toFile().deleteTreeSafely(within = root.parent.toFile())
        }
    }

    private fun attach(root: Path, state: Path, allowStart: Boolean = true): AgentWorkspaceConnection =
        AgentWorkspaceConnection.open(root.toFile(), state, runtimes = emptyMap(), allowStart = allowStart,
            discover = { ProviderCapability(it) })

    private fun send(
        http: HttpClient,
        owner: AgentWorkspaceConnection,
        workspace: String,
        arguments: JsonObject,
        authorized: Boolean = true,
    ): HttpResponse<ByteArray> {
        val endpoint = AgentWorkspaceJson.parseToJsonElement(Files.readString(owner.discoveryFile)).jsonObject
        val port = endpoint.getValue("port").jsonPrimitive.int
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/operations"))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(buildJsonObject {
                put("version", 1)
                put("workspaceRoot", workspace)
                put("operation", WorkspacePlanChunkOperation)
                put("arguments", arguments)
            }.toString()))
        if (authorized) request.header("Authorization", "Bearer ${endpoint.getValue("token").jsonPrimitive.content}")
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray())
    }
}
