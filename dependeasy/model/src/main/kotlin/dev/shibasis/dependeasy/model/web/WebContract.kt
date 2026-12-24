@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.dependeasy.model.web

import dev.shibasis.dependeasy.model.NodeId
import dev.shibasis.dependeasy.model.Vitest
import dev.shibasis.dependeasy.model.workers.WorkerDeployment
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class WebContract(
    val schema: Int = 1,
    val component: String,
    val directory: String,
    val aliases: Map<String, String> = emptyMap(),
    val assets: Map<String, String> = emptyMap(),
    val packages: Map<String, String> = emptyMap(),
    val workspaces: List<String> = emptyList(),
    val dataSources: Map<String, String> = emptyMap(),
    val kotlinDirectory: String? = null,
    val resources: String? = null,
    val moduleName: String? = null,
    val target: String = "es2022",
    val assetFileNames: String = "assets/[name]-[hash][extname]",
    @EncodeDefault(EncodeDefault.Mode.NEVER) val tests: Vitest? = null,
)

@Serializable
data class WorkerFleetContract(val schema: Int = 1, val workers: List<WorkerDeployable>,
    val defaultEnvironment: String? = null)

@Serializable
data class WorkerDeployable(
    val name: String,
    val node: NodeId,
    val directory: String,
    val configurations: Map<String, String>,
    val services: Map<String, String>,
    val deployments: List<WorkerDeployment> = emptyList(),
    val settings: Map<String, JsonObject> = emptyMap(),
)
