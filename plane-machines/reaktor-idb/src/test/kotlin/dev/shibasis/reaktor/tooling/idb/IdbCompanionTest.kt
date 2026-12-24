package dev.shibasis.reaktor.tooling.idb

import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

class IdbCompanionTest {
    @Test
    fun usesTheWorktreeStashFromAProductDirectory() {
        val checkout = createTempDirectory("idb-checkout").toFile().canonicalFile
        val git = checkout.resolve(".git")
        val product = checkout.resolve("product")
        try {
            git.createNewFile()
            product.mkdir()

            assertEquals(checkout.resolve(".stash/idb"), IdbCompanion.workingDirectory(product))
        } finally {
            product.delete()
            git.delete()
            checkout.delete()
        }
    }
}
