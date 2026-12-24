package dev.shibasis.reaktor.cloud.api

import dev.shibasis.dependeasy.files.deleteTreeSafely
import dev.shibasis.reaktor.cloud.http.CheckoutConfig
import dev.shibasis.reaktor.cloud.http.ConfigInputException
import dev.shibasis.reaktor.cloud.http.CredentialName
import dev.shibasis.reaktor.cloud.http.Credentials
import dev.shibasis.reaktor.cloud.http.readConfig
import dev.shibasis.reaktor.cloud.withConfigCheckout
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudDeclarationsTest {
    @Test fun infrastructureKubeconfigFollowsTheLayoutUntilTheWorkspaceOverridesIt() = withConfigCheckout { checkout ->
        checkout.put(checkout.root, ".dependeasy-ownership.json", """{
            "privateBuilds":["operator"],"locations":{"operator":{"kubernetes":["infra/cluster","operator/cloud/k3s"]}}
        }""")
        checkout.put(checkout.root, CloudDeclarations.SharedPath, """{
            "kubernetes":{"kubeconfig":"operator/cloud/k3s/kubeconfig","workspaceKubeconfig":"kubeconfig"}
        }""")
        val legacy = checkout.put(checkout.workspace, "cloud/k3s/kubeconfig", "synthetic")
        fun selected() = assertNotNull(CloudDeclarations.of(checkout.workspace).kubernetes).kubeconfigFile(checkout.workspace)
        assertEquals(legacy, selected())
        val current = checkout.put(checkout.root, "infra/cluster/kubeconfig", "synthetic")
        assertEquals(current, selected())
        val override = checkout.put(checkout.workspace, "override.yaml", "synthetic")
        checkout.put(checkout.workspace, CloudDeclarations.OverridePath, """{"kubernetes":{"kubeconfig":"override.yaml"}}""")
        assertEquals(override, selected())
    }

    @Test fun aSymlinkedLinkedWorktreeProductCannotSelectTheMainCheckout(): Unit = withConfigCheckout { checkout ->
        checkout.put(checkout.root, CloudDeclarations.SharedPath, """{"docker":{}}""")
        checkout.git("-c", "user.name=Config test", "-c", "user.email=config@example.invalid", "commit", "-qm", "synthetic")
        val linked = checkout.root.resolve("linked")
        checkout.git("worktree", "add", "--quiet", "--detach", linked.path)
        val workspace = linked.resolve("operator")
        assertTrue(workspace.deleteTreeSafely(within = linked))
        Files.createSymbolicLink(workspace.toPath(), checkout.workspace.toPath())
        assertEquals(workspace.toPath(), assertFailsWith<ConfigInputException> { CloudDeclarations.of(workspace) }.path)
    }

    @Test fun aTrackedRootMarkerSelectsEligibleChildrenByName() = withConfigCheckout { checkout ->
        checkout.put(checkout.workspace, CloudDeclarations.Path, "{}")
        val shared = checkout.put(checkout.root, CloudDeclarations.SharedPath, "{}")
        checkout.put(checkout.root, "settings.gradle.kts", """rootProject.name = "another-checkout"
            |includeBuild("operator")
            |""".trimMargin())
        val marker = checkout.put(checkout.root, ".reaktor/shared-config", "operator\n")
        checkout.git("rm", "--quiet", "--cached", "--", ".reaktor/shared-config")
        assertNull(CloudDeclarations.of(checkout.workspace).source)
        checkout.git("add", "--", ".reaktor/shared-config")
        assertEquals(shared, CloudDeclarations.of(checkout.workspace).source)
        marker.writeText("different-child\n")
        assertNull(CloudDeclarations.of(checkout.workspace).source)
    }

    @Test fun locatorsRejectParentTraversalAndHideMalformedValues(): Unit = withConfigCheckout { checkout ->
        checkout.put(checkout.root, "config/cluster.yaml", "synthetic")
        for (locator in listOf("config/../config/cluster.yaml", "synthetic\\u0000private-value")) {
            val source = checkout.put(checkout.root, CloudDeclarations.SharedPath, """{"kubernetes":{"kubeconfig":"$locator"}}""")
            val error = assertFailsWith<ConfigInputException> {
                CloudDeclarations.of(checkout.workspace).kubernetes?.kubeconfigFile(checkout.workspace)
            }
            assertEquals("Invalid configuration input at ${source.path} (kubernetes.kubeconfig)", error.message)
            assertEquals(null, error.cause)
        }
    }

    @Test fun selectedConfigIsNotReopenedByPath() = withConfigCheckout { checkout ->
        val input = checkout.put(checkout.root, CloudDeclarations.SharedPath, "synthetic-original")
        val selected = assertNotNull(CheckoutConfig(checkout.workspace).shared(CloudDeclarations.SharedPath))
        Files.move(input.toPath(), input.resolveSibling("moved.json").toPath())
        checkout.put(checkout.root, CloudDeclarations.SharedPath, "synthetic-replacement")
        assertEquals("synthetic-original", readConfig(selected) { it })
    }

    @Test fun absentDeclaredKubeconfigFallsThroughButAnInvalidFileDoesNot(): Unit = withConfigCheckout { checkout ->
        val home = checkout.root.resolve("synthetic-home")
        val fallback = checkout.put(home, ".kube/config", "synthetic")
        checkout.put(checkout.root, CloudDeclarations.SharedPath, """{"kubernetes":{"kubeconfig":"cluster.yaml"}}""")
        val site = CloudDeclarations.of(checkout.workspace).kubernetes
        val diagnostic = mutableListOf<String>()
        fun selected(env: String? = null) = selectKubeconfig(site, checkout.workspace, home, env, diagnostic::add).path
        assertEquals(fallback, selected(checkout.root.resolve("missing.yaml").path))
        assertEquals("declared kubeconfig absent at ${checkout.root}/cluster.yaml; home: ${fallback.path}", diagnostic.last())
        val environment = checkout.put(home, "kubeconfig", "synthetic")
        assertEquals(environment, selected(environment.path))
        assertEquals("declared kubeconfig absent at ${checkout.root}/cluster.yaml; KUBECONFIG: ${environment.path}", diagnostic.last())
        val declared = checkout.put(checkout.root, "cluster.yaml", "synthetic")
        assertEquals(declared, selected(environment.path))
        assertEquals(declared.path, diagnostic.last())
        assertTrue(declared.delete())
        assertTrue(declared.mkdir())
        assertFailsWith<ConfigInputException> { selected(environment.path) }
    }

    @Test fun sharedConfigSettingsAndMarkerCannotUseFilesystemAliases(): Unit = withConfigCheckout { checkout ->
        val alternate = checkout.put(checkout.root, "alternate.gradle.kts", """includeBuild("operator")""")
        val settings = checkout.root.resolve("settings.gradle.kts")
        assertTrue(settings.delete())
        Files.createSymbolicLink(settings.toPath(), alternate.toPath())
        assertEquals(settings.toPath(), assertFailsWith<ConfigInputException> { CloudDeclarations.of(checkout.workspace) }.path)
        assertTrue(settings.delete())
        settings.writeText(alternate.readText())
        val directory = checkout.root.resolve(".reaktor")
        val real = checkout.root.resolve("alternate-marker")
        Files.move(directory.toPath(), real.toPath())
        Files.createSymbolicLink(directory.toPath(), real.toPath())
        val failure = assertFailsWith<ConfigInputException> { CloudDeclarations.of(checkout.workspace) }
        assertEquals(directory.resolve("shared-config").toPath(), failure.path)
    }

    @Test fun resolvesEachDeclarationAgainstItsOrigin() = withConfigCheckout { checkout ->
        val (root, workspace) = checkout.root to checkout.workspace
        val legacy = checkout.put(workspace, CloudDeclarations.Path, """{"kubernetes":{"kubeconfig":"cluster.yaml"}}""")
        val oldKube = checkout.put(workspace, "cluster.yaml", "old")
        val newKube = checkout.put(root, "operator/shared-cluster.yaml", "shared")
        val shared = checkout.put(root, CloudDeclarations.SharedPath, """{
            "kubernetes":{"kubeconfig":"operator/shared-cluster.yaml"},
            "grafana":{"url":"https://grafana.example","token":{"file":"auth.env","key":"TOKEN"}}
        }""")
        val auth = checkout.put(root, "auth.env", "TOKEN=synthetic")
        val config = CloudDeclarations.of(workspace)
        assertEquals(shared, config.source)
        assertEquals(newKube, config.kubernetes?.kubeconfigFile(workspace))
        val credential = Credentials(workspace) { null }.resolveWithSource(assertNotNull(config.grafana?.token))
        assertEquals(auth.path, credential.source)
        assertEquals("synthetic", credential.value)
        assertTrue(legacy.delete())
        assertEquals(shared, CloudDeclarations.of(workspace).source)

        val override = checkout.put(workspace, CloudDeclarations.OverridePath, """{"kubernetes":{"kubeconfig":"cluster.yaml"}}""")
        val merged = CloudDeclarations.of(workspace)
        assertEquals(oldKube, merged.kubernetes?.kubeconfigFile(workspace))
        assertEquals(config.grafana, merged.grafana)
        assertTrue(shared.delete())
        val localOnly = CloudDeclarations.of(workspace)
        assertEquals(override, localOnly.source)
        assertEquals(oldKube, localOnly.kubernetes?.kubeconfigFile(workspace))
        assertTrue(override.delete())
        checkout.put(workspace, CloudDeclarations.Path, """{"kubernetes":{"kubeconfig":"cluster.yaml"}}""")
        assertEquals(CloudDeclarations(), CloudDeclarations.of(workspace))
    }

    @Test fun aPresentInvalidDeclarationNeverUsesTheLegacyFile() = withConfigCheckout { checkout ->
        checkout.put(checkout.workspace, CloudDeclarations.Path, "{}")
        val shared = checkout.put(checkout.root, CloudDeclarations.SharedPath, "{synthetic-invalid")
        val failure = assertFailsWith<ConfigInputException> { CloudDeclarations.of(checkout.workspace) }
        assertEquals(shared.toPath(), failure.path)
        assertTrue(!failure.message.orEmpty().contains("synthetic-invalid"))
        assertTrue(shared.delete())
        assertTrue(shared.mkdir())
        assertEquals(shared.toPath(), assertFailsWith<ConfigInputException> { CloudDeclarations.of(checkout.workspace) }.path)
    }

    @Test fun anUnapprovedWorkspaceCannotReadTheSharedFile() = withConfigCheckout { checkout ->
        checkout.put(checkout.workspace, CloudDeclarations.Path, "{}")
        checkout.put(checkout.root, CloudDeclarations.SharedPath, "{synthetic-invalid")
        checkout.git("rm", "--quiet", "--cached", "--", "operator/.reaktor/shared-config")
        assertNull(CloudDeclarations.of(checkout.workspace).source)
    }

    @Test fun aStandaloneCheckoutUsesItsOwnDeclaration() = withConfigCheckout { checkout ->
        val workspace = checkout.root.resolve("standalone").apply { mkdir() }
        checkout.git("-C", workspace.path, "init", "--quiet")
        val source = checkout.put(workspace, CloudDeclarations.Path, """{"kubernetes":{"kubeconfig":"cluster.yaml"}}""")
        assertEquals(source, CloudDeclarations.of(workspace).source)
        assertEquals(workspace.resolve("cluster.yaml"), CloudDeclarations.of(workspace).kubernetes?.kubeconfigFile(workspace))
    }

    @Test fun anEscapingSharedDirectoryOrDeclaredLocatorIsRejected(): Unit = withConfigCheckout { checkout ->
        val origin = File(checkout.root, "config")
        Files.createSymbolicLink(origin.toPath(), checkout.root.parentFile.toPath())
        assertFailsWith<ConfigInputException> { CloudDeclarations.of(checkout.workspace) }
        assertTrue(origin.delete())
        checkout.put(checkout.root, CloudDeclarations.SharedPath, """{"kubernetes":{"kubeconfig":"../elsewhere"}}""")
        assertFailsWith<ConfigInputException> { CloudDeclarations.of(checkout.workspace).kubernetes?.kubeconfigFile(checkout.workspace) }
        assertFailsWith<ConfigInputException> { Credentials(checkout.workspace) { null }.resolve(CredentialName("../elsewhere", "TOKEN")) }
    }
}
