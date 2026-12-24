package dev.shibasis.dependeasy.model.web

import dev.shibasis.dependeasy.model.Workspace
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.File

object PnpmMembership {
    fun patterns(definition: File, read: (File) -> String = { it.readText() }): List<String> {
        if (!definition.isFile) return emptyList()
        require(definition.length() <= 1_048_576) { "Workspace definition is too large" }
        val parser = Yaml(SafeConstructor(LoaderOptions().apply { codePointLimit = 1_048_576 }))
        val document = parser.load<Map<String, Any?>>(read(definition)).orEmpty()
        return (document["packages"] as? List<*>).orEmpty().map {
            require(it is String) { "pnpm workspace package patterns must be strings" }
            it
        }
    }
}
