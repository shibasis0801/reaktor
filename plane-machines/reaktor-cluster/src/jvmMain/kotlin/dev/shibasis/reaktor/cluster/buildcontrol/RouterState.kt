package dev.shibasis.reaktor.cluster.build

import dev.shibasis.reaktor.cluster.ClusterCommands
import dev.shibasis.reaktor.cluster.ClusterLocations
import dev.shibasis.reaktor.cluster.worktreeRegistration
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Files
import java.nio.file.Path

class RouterState(val state: Path, val workspace: Path = ClusterLocations.workspace(state).toRealPath()) {
    val config: JsonObject = ControlFiles.read(state.resolve("config.json"))
    val host: String = config.text("host") ?: throw IllegalArgumentException("The router configuration names no worker host")
    val remote: String = config.text("remote_root") ?: throw IllegalArgumentException("The router configuration names no worker folder")
    val projects: List<String> = (config["projects"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

    fun slotRoots(): List<Path> {
        val configured = Path.of(config.text("local_slots_root") ?: state.resolve("slots").toString())
        require(configured.isAbsolute && configured.normalize() == configured && configured.parent == state && configured.fileName.toString() in SlotFolders) {
            "Slot root must be a managed state child"
        }
        return (listOf(configured) + SlotFolders.map(state::resolve).filter { Files.exists(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }).distinct().onEach { root ->
            require(generateSequence(root) { it.parent }.none(Files::isSymbolicLink)) { "Slot roots and their ancestors must be real directories" }
            require(!Files.exists(root) || Files.isDirectory(root)) { "Slot root is not a directory" }
        }
    }

    fun slotRemote(index: Int, worktree: String?): String = when {
        worktree != null -> "$remote/.remote-dev/agent-worktrees/$worktree/slots/job-$index"
        index == 0 -> remote
        else -> "$remote/.remote-dev/slots/job-$index"
    }

    fun worktree(workspace: Path, project: String, commands: ClusterCommands): String? {
        val registry = state.resolve("worktrees").takeIf(Files::isDirectory) ?: return null
        return Files.list(registry).use { files -> files.sorted().toList() }.firstNotNullOfOrNull { file ->
            worktreeRegistration(file, this.workspace, projects, commands, ControlFiles::read)
                ?.takeIf { it.checkoutParent == workspace && project in it.projects }?.identity
        }
    }

    companion object {
        private val SlotFolders = listOf("slots", "slots.noindex")
    }
}

internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
