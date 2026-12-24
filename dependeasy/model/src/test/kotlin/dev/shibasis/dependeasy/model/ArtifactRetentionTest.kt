package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.workspace.ArtifactRetention
import dev.shibasis.dependeasy.model.workspace.GradleProtocol
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ArtifactRetentionTest {
    @TempDir lateinit var directory: File

    private val day = 86_400_000L
    private val now = System.currentTimeMillis()
    private val receipts get() = directory.resolve(GradleProtocol.ReceiptDirectory)
    private val deploy get() = directory.resolve("${GradleProtocol.PlanDirectory}/deploy")
    private val compile = NodeId.task("fixture", ":app:compileKotlin")
    private val lint = NodeId.task("fixture", ":app:lint")

    private fun receipt(name: String, daysAgo: Long, nodes: List<NodeId> = emptyList(), tasks: List<NodeId> = emptyList()): File {
        val finished = now - daysAgo * day
        return receipts.resolve("$name.json").apply {
            parentFile.mkdirs()
            writeText(BuildModelReader.json.encodeToString(RunReceipt.serializer(), RunReceipt(run = name, build = "fixture",
                requestedNodes = nodes, requestedTasks = emptyList(), startedAtEpochMillis = finished, finishedAtEpochMillis = finished,
                status = ReceiptStatus.Succeeded, tasks = tasks.map { TaskObservation(it, TaskOutcome.Executed, finished, 0) })))
            setLastModified(finished)
        }
    }

    private fun bundle(run: String, daysAgo: Long): File = deploy.resolve("bundles/$run").apply {
        mkdirs()
        resolve("worker.js").apply { writeText("export default {}") }.setLastModified(now - daysAgo * day)
        setLastModified(now - daysAgo * day)
    }

    @Test fun `receipts older than a week go unless one is the newest for a node or task`() {
        val superseded = receipt("superseded", 20, nodes = listOf(compile))
        val fresh = receipt("fresh", 1, nodes = listOf(compile))
        val olderLint = receipt("older-lint", 40, tasks = listOf(lint))
        val lastLint = receipt("last-lint", 30, tasks = listOf(lint))
        val damaged = receipts.resolve("damaged.json").apply { writeText("{") }.also { it.setLastModified(now - 50 * day) }
        val release = receipts.resolve("deploy/release.json").apply { parentFile.mkdirs(); writeText("{}") }.also { it.setLastModified(now - 50 * day) }

        assertEquals(listOf(olderLint, superseded).sorted(), ArtifactRetention.receipts(receipts, now))
        assertTrue(listOf(fresh, lastLint, damaged, release).all(File::isFile))
        assertEquals(listOf("damaged.json", "fresh.json", "last-lint.json"), receipts.listFiles().orEmpty().filter(File::isFile).map(File::getName).sorted())
    }

    @Test fun `receipt retention runs at most once a day`() {
        receipt("fresh", 1, nodes = listOf(compile))
        assertEquals(emptyList(), ArtifactRetention.receipts(receipts, now))
        val stale = receipt("stale", 20, nodes = listOf(compile))
        assertEquals(emptyList(), ArtifactRetention.receipts(receipts, now + day / 2))
        assertTrue(stale.isFile)
        assertEquals(listOf(stale), ArtifactRetention.receipts(receipts, now + 2 * day))
    }

    @Test fun `deploy bundles go after three days unless a current plan names them`() {
        val named = bundle("named", 10)
        val orphan = bundle("orphan", 10)
        val recent = bundle("recent", 1)
        deploy.resolve("plan.json").writeText("""{"bundle":"${named.absolutePath}"}""")
        val outside = directory.resolve("outside").apply { mkdirs(); resolve("keep.txt").writeText("keep") }
        val link = Files.createSymbolicLink(deploy.resolve("bundles/link").toPath(), outside.toPath())

        assertEquals(listOf(orphan), ArtifactRetention.bundles(directory, now))
        assertTrue(named.isDirectory && recent.isDirectory && !orphan.exists())
        assertTrue(Files.isSymbolicLink(link) && outside.resolve("keep.txt").isFile)
    }

    @Test fun `bundles stay when a plan does not name its bundle or cannot be read`() {
        val orphan = bundle("orphan", 10)
        deploy.resolve("plan.json").writeText("{}")
        assertEquals(emptyList(), ArtifactRetention.bundles(directory, now))
        deploy.resolve("plan.json").writeText("{")
        assertFailsWith<Exception> { ArtifactRetention.bundles(directory, now) }
        assertTrue(orphan.isDirectory)
    }

    @Test fun `non-bundle deploy plans do not block orphan worker bundle cleanup`() {
        val named = bundle("named", 10)
        val orphan = bundle("orphan", 10)
        deploy.resolve("worker-plan.json").writeText("""{"bundle":"${named.absolutePath}"}""")
        deploy.resolve("server-rollout.json").writeText("""{"containerIndex":0,"image":"app:1","spec":{}}""")
        deploy.resolve("rollback.json").writeText("""{"bundle":null,"spec":{}}""")

        assertEquals(listOf(orphan), ArtifactRetention.bundles(directory, now))
        assertTrue(named.isDirectory && !orphan.exists())
    }

    @Test fun `workspace retention prunes stale plans runs and requests`() {
        val oldPlan = directory.resolve("${GradleProtocol.PlanDirectory}/old.json").apply {
            parentFile.mkdirs(); writeText("{}"); setLastModified(now - 10 * day)
        }
        val freshPlan = directory.resolve("${GradleProtocol.PlanDirectory}/fresh.json").apply {
            parentFile.mkdirs(); writeText("{}"); setLastModified(now - day / 2)
        }
        val oldRequest = directory.resolve("${GradleProtocol.RequestDirectory}/old.json").apply {
            parentFile.mkdirs(); writeText("{}"); setLastModified(now - 10 * day)
        }

        val removed = ArtifactRetention.workspace(directory, now)
        assertTrue(oldPlan in removed && oldRequest in removed)
        assertTrue(freshPlan.isFile && !oldPlan.exists() && !oldRequest.exists())
    }
}
