package dev.shibasis.reaktor.conductor.appserver

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CodexAppServerExecutableTest {
    @Test fun configuredExecutableWinsOverBothStandardLocations() = withApplications { root, applications ->
        applications.forEach { executable(it.resolve(BundledCodexExecutable)) }
        val app = root.resolve("Custom Apps/ChatGPT.app")
        val override = executable(app.resolve(BundledCodexExecutable))
        val selection = resolveCodexAppServerExecutable(override.path, applications)
        assertEquals(override.path, selection.requireCommand())
        assertEquals(app, selection.desktopApplication)
        assertNull(selection.finding)
    }

    @Test fun systemBundleWinsOverUserBundle() = withApplications { _, applications ->
        val binaries = applications.map { executable(it.resolve(BundledCodexExecutable)) }
        val selection = resolveCodexAppServerExecutable(null, applications)
        assertEquals(binaries.first().path, selection.requireCommand())
        assertEquals(applications.first(), selection.desktopApplication)
        assertNull(selection.finding)
    }

    @Test fun nonExecutableSystemBundleFallsBackToUserBundle() = withApplications { _, applications ->
        applications.first().resolve(BundledCodexExecutable).apply {
            parentFile.mkdirs()
            writeText("")
            check(setExecutable(false))
        }
        val binary = executable(applications.last().resolve(BundledCodexExecutable))
        val selection = resolveCodexAppServerExecutable(" ", applications)
        assertEquals(binary.path, selection.requireCommand())
        assertEquals(applications.last(), selection.desktopApplication)
        assertNull(selection.finding)
    }

    @Test fun missingBundledExecutablesReportPathFallback() = withApplications { _, applications ->
        val selection = resolveCodexAppServerExecutable(null, applications)
        assertEquals("codex", selection.requireCommand())
        assertNull(selection.desktopApplication)
        assertContains(checkNotNull(selection.finding), "Using codex from PATH")
        assertContains(checkNotNull(selection.finding), CodexCliSetting)
    }

    @Test fun invalidOverrideReportsTheSettingEvenWithAnInstalledBundle() = withApplications { root, applications ->
        executable(applications.first().resolve(BundledCodexExecutable))
        val selection = resolveCodexAppServerExecutable(root.resolve("missing-cli").path, applications)
        assertNull(selection.command)
        assertNull(selection.desktopApplication)
        val failure = assertFailsWith<IllegalStateException> { selection.requireCommand() }
        assertEquals(selection.finding, failure.message)
        assertContains(checkNotNull(selection.finding), CodexCliSetting)
    }

    private fun executable(file: File): File = file.apply {
        parentFile.mkdirs()
        writeText("#!/bin/sh\nexit 0\n")
        check(setExecutable(true))
    }

    private fun withApplications(checkSelection: (File, List<File>) -> Unit) {
        val root = createTempDirectory("codex-cli-discovery").toFile()
        try {
            checkSelection(root, listOf(root.resolve("system/Applications/ChatGPT.app"), root.resolve("user/Applications/ChatGPT.app")))
        } finally {
            root.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
