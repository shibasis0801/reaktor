package dev.shibasis.dependeasy.model.deploy

import kotlinx.serialization.json.*

internal class ServerPodTemplate(val template: JsonObject, val containerIndex: Int) {
    private val metadata = template["metadata"]?.jsonObject
    private val annotations = metadata?.get("annotations")?.jsonObject
    private val pod = template.getValue("spec").jsonObject
    private val container = pod.getValue("containers").jsonArray[containerIndex].jsonObject

    private fun named(parent: JsonObject, array: String, name: String): JsonObject? {
        val matches = parent[array]?.jsonArray.orEmpty().map { it.jsonObject }.filter { it["name"]?.jsonPrimitive?.content == name }
        require(matches.size <= 1) { "An owned pod field is ambiguous" }
        return matches.singleOrNull()
    }

    fun state(fields: ServerOtelFields, declared: Boolean = false): ServerPodState {
        val agent = fields.agent
        return ServerPodState(fields.annotations.sorted().associateWith { annotations?.get(it) },
            fields.environment.sorted().associateWith { name ->
                named(container, "env", name)?.also {
                    require(it["valueFrom"] == null) { "An owned server environment field uses a reference" }
                }
            },
            agent?.let { named(pod, "initContainers", it)?.let { init ->
                require(!declared || AgentEnvironment.none { it in init }) { "The managed agent declaration cannot own environment inputs" }
                normalizeInit(init)
            } },
            agent?.let { named(pod, "volumes", it) },
            agent?.let { name -> named(container, "volumeMounts", name)?.let { mount ->
                JsonObject(mount.filterNotDefault("readOnly", JsonPrimitive(false)))
            } }, if (fields.startupProbe) startupProbe() else null)
    }

    fun patch(fields: ServerPodState, ownership: ServerOtelFields, image: String, oldImage: String,
        uid: String, resourceVersion: String): JsonArray = buildJsonArray {
        fun addOperation(op: String, path: String, value: JsonElement? = null) = add(buildJsonObject {
            put("op", op)
            put("path", path)
            if (value != null) put("value", value)
        })
        val base = "/spec/template"
        val podPath = "$base/spec"
        val app = "$podPath/containers/$containerIndex"
        addOperation("test", "/metadata/uid", JsonPrimitive(uid))
        addOperation("test", "/metadata/resourceVersion", JsonPrimitive(resourceVersion))
        addOperation("test", "$app/image", JsonPrimitive(oldImage))
        if (oldImage != image) addOperation("replace", "$app/image", JsonPrimitive(image))

        val wantedAnnotations = fields.annotations.mapNotNull { (key, value) -> value?.let { key to it } }.toMap()
        if (annotations == null && wantedAnnotations.isNotEmpty()) {
            if (metadata == null) addOperation("add", "$base/metadata",
                buildJsonObject { put("annotations", JsonObject(wantedAnnotations)) })
            else addOperation("add", "$base/metadata/annotations", JsonObject(wantedAnnotations))
        } else fields.annotations.forEach { (key, value) ->
            val old = annotations?.get(key)
            val path = "$base/metadata/annotations/${pointer(key)}"
            if (old != value) addOperation(if (value == null) "remove" else "add", path, value)
        }

        fun editInit(item: JsonObject, wanted: JsonObject?, path: String) {
            if (wanted == null) {
                require(AgentEnvironment.none { !item[it]?.jsonArray.isNullOrEmpty() }) { "The managed agent has unrelated environment inputs" }
                addOperation("remove", path)
                return
            }
            val keys = (item.keys + wanted.keys) - AgentEnvironment
            for (key in keys) {
                val value = wanted[key]
                if (item[key] != value) addOperation(if (value == null) "remove" else "add", "$path/${pointer(key)}", value)
            }
        }

        fun editArray(parent: JsonObject, parentPath: String, field: String, wanted: Map<String, JsonObject?>) {
            val entries = parent[field]?.jsonArray
            val path = "$parentPath/$field"
            if (entries == null) {
                val values = wanted.values.filterNotNull()
                if (values.isNotEmpty()) addOperation("add", path, JsonArray(values))
                return
            }
            val existing = entries.map { it.jsonObject }
            existing.indices.reversed().forEach { index ->
                val item = existing[index]
                val name = item.getValue("name").jsonPrimitive.content
                if (name in wanted) {
                    val value = wanted[name]
                    val comparable = when (field) {
                        "initContainers" -> normalizeInit(item)
                        "volumeMounts" -> JsonObject(item.filterNotDefault("readOnly", JsonPrimitive(false)))
                        else -> item
                    }
                    if (value != comparable) {
                        if (field == "initContainers") editInit(item, value, "$path/$index")
                        else addOperation(if (value == null) "remove" else "replace", "$path/$index", value)
                    }
                }
            }
            val names = existing.map { it.getValue("name").jsonPrimitive.content }.toSet()
            wanted.filterKeys { it !in names }.values.filterNotNull().forEach { addOperation("add", "$path/-", it) }
        }

        editArray(container, app, "env", fields.environment)
        ownership.agent?.let { agent ->
            editArray(pod, podPath, "initContainers", mapOf(agent to fields.initContainer))
            editArray(pod, podPath, "volumes", mapOf(agent to fields.volume))
            editArray(container, app, "volumeMounts", mapOf(agent to fields.mount))
        }
        if (ownership.startupProbe && fields.startupProbe != startupProbe()) {
            val op = if (fields.startupProbe == null) "remove" else "add"
            addOperation(op, "$app/startupProbe", fields.startupProbe)
        }
    }

    private fun startupProbe(): JsonObject? = container["startupProbe"]?.jsonObject?.let { probe ->
        val fields = probe.filterNotDefault("initialDelaySeconds", JsonPrimitive(0))
            .filterNotDefault("successThreshold", JsonPrimitive(1))
            .filterNotDefault("timeoutSeconds", JsonPrimitive(1))
            .filterNotDefault("periodSeconds", JsonPrimitive(10))
            .filterNotDefault("failureThreshold", JsonPrimitive(3))
        val httpGet = probe["httpGet"]?.jsonObject
        JsonObject(if (httpGet == null) fields else fields +
            ("httpGet" to JsonObject(httpGet.filterNotDefault("scheme", JsonPrimitive("HTTP")))))
    }

    private fun normalizeInit(value: JsonObject): JsonObject {
        val image = value.getValue("image").jsonPrimitive.content
        val pullPolicy = if (image.endsWith(":latest") || ':' !in image.substringAfterLast('/')) "Always" else "IfNotPresent"
        return JsonObject((value - AgentEnvironment).filterNotDefault("imagePullPolicy", JsonPrimitive(pullPolicy))
            .filterNotDefault("terminationMessagePath", JsonPrimitive("/dev/termination-log"))
            .filterNotDefault("terminationMessagePolicy", JsonPrimitive("File"))
            .filterNotDefault("resources", JsonObject(emptyMap())))
    }

    private fun Map<String, JsonElement>.filterNotDefault(name: String, default: JsonElement) =
        if (get(name) == default) this - name else this

    private fun pointer(key: String) = key.replace("~", "~0").replace("/", "~1")

    private companion object {
        val AgentEnvironment = setOf("env", "envFrom")
    }
}
