package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceFolder
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith

class AgentWorkspaceFolderTest {

    @Test fun admitsSiblingAndNestedGitWorktreesSharingCommonDirWithRegisteredWorkspace() {
        val temp = Files.createTempDirectory("agent-worktree-folder-").toFile().canonicalFile
        try {
            val main = File(temp, "main-repo").apply { mkdirs() }
            val commonGit = File(main, ".git").apply { mkdirs() }
            val siblingAdmin = File(commonGit, "worktrees/feature-a").apply { mkdirs() }
            File(siblingAdmin, "commondir").writeText("../..\n")
            val sibling = File(temp, "worktrees/feature-a").apply { mkdirs() }
            val siblingSub = File(sibling, "modules/core").apply { mkdirs() }
            File(sibling, ".git").writeText("gitdir: ${siblingAdmin.path}\n")

            val nestedAdmin = File(commonGit, "worktrees/nested-b").apply { mkdirs() }
            File(nestedAdmin, "commondir").writeText("../..\n")
            val nested = File(main, ".worktrees/nested-b").apply { mkdirs() }
            val nestedSub = File(nested, "src").apply { mkdirs() }
            File(nested, ".git").writeText("gitdir: ${nestedAdmin.path}\n")

            assertEquals(
                AgentWorkspaceFolder(main, sibling),
                AgentWorkspaceFolder.resolve(sibling.path, listOf(main)),
            )
            assertEquals(
                AgentWorkspaceFolder(main, siblingSub),
                AgentWorkspaceFolder.resolve(siblingSub.path, listOf(main)),
            )
            assertEquals(
                AgentWorkspaceFolder(main, nestedSub),
                AgentWorkspaceFolder.resolve(nestedSub.path, listOf(main)),
            )
        } finally {
            temp.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test fun rejectsForeignWorktreesAndSymlinkEscapesToSiblingWorktrees() {
        val temp = Files.createTempDirectory("agent-worktree-reject-").toFile().canonicalFile
        try {
            val registered = File(temp, "registered").apply { mkdirs() }
            File(registered, ".git").mkdirs()

            val foreignRepo = File(temp, "foreign").apply { mkdirs() }
            val foreignAdmin = File(foreignRepo, ".git/worktrees/other").apply { mkdirs() }
            val foreignWorktree = File(temp, "worktrees/other").apply { mkdirs() }
            File(foreignWorktree, ".git").writeText("gitdir: ${foreignAdmin.path}\n")

            assertFails { AgentWorkspaceFolder.resolve(foreignWorktree.path, listOf(registered)) }

            val nestedForeign = File(registered, "unregistered-sub").apply { mkdirs() }
            File(nestedForeign, ".git").writeText("gitdir: ${foreignAdmin.path}\n")
            assertFailsWith<IllegalArgumentException> {
                AgentWorkspaceFolder.resolve(nestedForeign.path, listOf(registered))
            }

            val siblingAdmin = File(registered, ".git/worktrees/ok").apply { mkdirs() }
            val sibling = File(temp, "worktrees/ok").apply { mkdirs() }
            File(sibling, ".git").writeText("gitdir: ${siblingAdmin.path}\n")
            val symlinkToSibling = Files.createSymbolicLink(File(temp, "alias-ok").toPath(), sibling.toPath())
            assertFailsWith<IllegalArgumentException> {
                AgentWorkspaceFolder.resolve(symlinkToSibling.toString(), listOf(registered))
            }
        } finally {
            temp.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
