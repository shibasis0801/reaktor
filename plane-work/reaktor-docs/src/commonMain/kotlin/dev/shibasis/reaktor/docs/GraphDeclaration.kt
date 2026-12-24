package dev.shibasis.reaktor.docs

data class GraphPort(
    val id: String,
    val anchor: String,
    val profile: String,
    val label: String? = null,
)

enum class RelationKind(val wire: String) {
    References("references"),
    Requires("requires"),
    Explains("explains"),
    Implements("implements"),
    Supersedes("supersedes"),
    DerivedFrom("derived-from"),
    ;

    companion object {
        fun fromWire(value: String): RelationKind? = entries.firstOrNull { it.wire == value }
    }
}

data class Endpoint(val document: String, val port: String) {
    override fun toString(): String = "$document#$port"

    companion object {
        fun parse(raw: String): Endpoint? {
            val parts = raw.split('#')
            if (parts.size != 2) return null
            val doc = parts[0]
            val port = parts[1]
            val badDoc = doc.isBlank() || doc.any(Char::isWhitespace)
            val badPort = port.isBlank() || port.any(Char::isWhitespace)
            return if (badDoc || badPort) null else Endpoint(doc, port)
        }
    }
}

data class Participant(
    val document: String?,
    val port: String,
    val role: String,
    val ordinal: Int = 0,
)

sealed interface GraphRelation {
    val id: String
    val kind: RelationKind

    data class Binary(
        override val id: String,
        override val kind: RelationKind,
        val from: String,
        val to: Endpoint,
    ) : GraphRelation

    data class Hyper(
        override val id: String,
        override val kind: RelationKind,
        val participants: List<Participant>,
    ) : GraphRelation
}

data class GraphDeclaration(
    val ports: List<GraphPort> = emptyList(),
    val relations: List<GraphRelation> = emptyList(),
    val declared: Boolean = false,
)

internal object GraphReader {
    fun read(
        frontmatter: String?,
        anchors: Set<String>,
        owner: String,
        profile: DocsProfile,
    ): Read<GraphDeclaration> {
        if (frontmatter.isNullOrBlank()) return Read(GraphDeclaration(declared = false))
        val tooLarge = frontmatter.length > DocsGrammar.MAX_BYTES ||
            frontmatter.encodeToByteArray().size > DocsGrammar.MAX_BYTES
        if (tooLarge) return readOversized(frontmatter, profile)
        val mentions = mentionsKey(frontmatter, "reaktor_graph")
        val mentionsLegacy = profile == DocsProfile.Site && mentionsKey(frontmatter, "doc_relations")
        return when (val parsed = FrontmatterYaml.parse(frontmatter)) {
            YamlParseResult.Empty -> Read(GraphDeclaration(declared = false))

            is YamlParseResult.Failed -> if (!mentions && !mentionsLegacy && profile == DocsProfile.PlanDag) {
                Read(GraphDeclaration(declared = false))
            } else {
                Read(
                    GraphDeclaration(declared = mentions || mentionsLegacy),
                    listOf(DocsProblem("frontmatter", "Could not parse frontmatter. ${parsed.message}")),
                )
            }

            is YamlParseResult.Parsed -> readRoot(parsed.root, anchors, owner, profile, mentions)
        }
    }

    private fun readOversized(frontmatter: String, profile: DocsProfile): Read<GraphDeclaration> {
        val head = frontmatter.take(DocsGrammar.MAX_BYTES)
        val declared = mentionsKey(head, "reaktor_graph") ||
            (profile == DocsProfile.Site && mentionsKey(head, "doc_relations"))
        return Read(
            GraphDeclaration(declared = declared),
            listOf(DocsProblem("frontmatter", "Frontmatter exceeds 512 KiB.")),
        )
    }

    private fun mentionsKey(frontmatter: String, key: String): Boolean =
        frontmatter.lineSequence().any { raw ->
            val afterIndent = raw.trimStart { it == ' ' || it == '\t' }
            val afterDelim = if (afterIndent.startsWith('{') || afterIndent.startsWith(',')) {
                afterIndent.drop(1).trimStart { it == ' ' || it == '\t' }
            } else {
                afterIndent
            }
            val rest = stripKey(afterDelim, key) ?: return@any false
            rest.trimStart { it == ' ' || it == '\t' }.startsWith(':')
        }

    private fun stripKey(text: String, key: String): String? = when {
        text.startsWith(key) -> text.substring(key.length)
        text.startsWith("'$key'") -> text.substring(key.length + 2)
        text.startsWith("\"$key\"") -> text.substring(key.length + 2)
        else -> null
    }

    private fun readRoot(
        root: YamlNode,
        anchors: Set<String>,
        owner: String,
        profile: DocsProfile,
        mentions: Boolean,
    ): Read<GraphDeclaration> {
        val map = root as? YamlNode.Mapping ?: return Read(
            GraphDeclaration(declared = mentions),
            listOf(DocsProblem("frontmatter", "Frontmatter must be a mapping.")),
        )
        val problems = mutableListOf<DocsProblem>()
        if (profile == DocsProfile.Site && map.entries.containsKey("doc_relations")) {
            problems += DocsProblem(
                "doc_relations",
                "$owner: move doc_relations into reaktor_graph; declare topology once.",
            )
        }
        val rawGraph = map.entries["reaktor_graph"] ?: return Read(
            GraphDeclaration(declared = problems.isNotEmpty()),
            problems,
        )
        val graphMap = rawGraph as? YamlNode.Mapping ?: return Read(
            GraphDeclaration(declared = true),
            problems + DocsProblem("reaktor_graph", "reaktor_graph must be a mapping."),
        )
        val reader = DeclarationValidator(anchors, owner, profile, problems)
        return reader.readGraph(graphMap)
    }
}

private class DeclarationValidator(
    private val anchors: Set<String>,
    private val owner: String,
    private val profile: DocsProfile,
    private val problems: MutableList<DocsProblem>,
) {
    fun readGraph(graph: YamlNode.Mapping): Read<GraphDeclaration> {
        val version = graph.entries["version"]
        if (version !is YamlNode.Whole || version.value != 1L) {
            problems += DocsProblem("reaktor_graph.version", "reaktor_graph.version must be the integer 1.")
        }
        val portIds = linkedSetOf<String>()
        val ports = readPorts(graph, portIds)
        val relations = readRelations(graph, portIds)
        return Read(GraphDeclaration(ports, relations, declared = true), problems.toList())
    }

    private fun readPorts(graph: YamlNode.Mapping, portIds: MutableSet<String>): List<GraphPort> {
        val rawPorts = sequenceOf(graph, "ports") ?: return emptyList()
        return rawPorts.mapIndexedNotNull { idx, item ->
            val loc = "reaktor_graph.ports[$idx]"
            val map = item as? YamlNode.Mapping
            if (map == null) {
                problems += DocsProblem(loc, "$loc must be a mapping.")
                return@mapIndexedNotNull null
            }
            val id = stringOf(map, "id", loc, allowEmpty = false) ?: return@mapIndexedNotNull null
            val anchor = stringOf(map, "anchor", loc, allowEmpty = true) ?: return@mapIndexedNotNull null
            val portProfile = stringOf(map, "profile", loc, allowEmpty = false) ?: return@mapIndexedNotNull null
            val label = if (map.entries.containsKey("label")) stringOf(map, "label", loc, allowEmpty = false) else null
            checkKeyShape("$loc.id", id, "DAG item key")
            if (!portIds.add(id)) {
                problems += DocsProblem("$loc.id", "Duplicate graph port ID $id.")
            }
            if (anchor.isNotEmpty() && anchor !in anchors) {
                problems += DocsProblem("$loc.anchor", "Graph port $id has a stale or ambiguous anchor #$anchor.")
            }
            GraphPort(id, anchor, portProfile, label)
        }
    }

    private fun readRelations(graph: YamlNode.Mapping, portIds: Set<String>): List<GraphRelation> {
        val rawRelations = sequenceOf(graph, "relations") ?: return emptyList()
        val seenIds = linkedSetOf<String>()
        return rawRelations.mapIndexedNotNull { idx, item ->
            val loc = "reaktor_graph.relations[$idx]"
            val map = item as? YamlNode.Mapping
            if (map == null) {
                problems += DocsProblem(loc, "$loc must be a mapping.")
                return@mapIndexedNotNull null
            }
            val id = stringOf(map, "id", loc, allowEmpty = false) ?: return@mapIndexedNotNull null
            checkKeyShape("$loc.id", id, "relation key")
            if (!seenIds.add(id)) {
                problems += DocsProblem("$loc.id", "Duplicate graph relation ID $id.")
            }
            if (map.entries.containsKey("participants")) {
                readHyperRelation(map, id, loc)
            } else {
                readBinaryRelation(map, id, loc, portIds)
            }
        }
    }

    private fun readBinaryRelation(
        map: YamlNode.Mapping,
        id: String,
        loc: String,
        portIds: Set<String>,
    ): GraphRelation.Binary? {
        val rawKind = stringOf(map, "kind", loc, allowEmpty = false) ?: return null
        val from = stringOf(map, "from", loc, allowEmpty = false) ?: return null
        val toRaw = stringOf(map, "to", loc, allowEmpty = false) ?: return null
        val kind = RelationKind.fromWire(rawKind)
        if (kind == null) {
            problems += DocsProblem("$loc.kind", "Graph relation $id has unsupported kind $rawKind.")
        }
        val validFrom = from in portIds || (profile == DocsProfile.PlanDag && DocsGrammar.validEndpoint(from))
        if (!validFrom) {
            problems += DocsProblem("$loc.from", "Graph relation $id has an unknown source port $from.")
        }
        val endpoint = validateBinaryTarget(id, loc, toRaw)
        return if (kind == null || endpoint == null) null else GraphRelation.Binary(id, kind, from, endpoint)
    }

    private fun validateBinaryTarget(id: String, loc: String, toRaw: String): Endpoint? {
        val endpoint = Endpoint.parse(toRaw)
        val validTo = endpoint != null && (profile == DocsProfile.Site || DocsGrammar.validEndpoint(toRaw))
        if (!validTo) {
            problems += DocsProblem("$loc.to", "Graph relation $id target must be document-id#port-id.")
            return null
        }
        val target = endpoint ?: return null
        if (profile == DocsProfile.Site && !DocsGrammar.validKey(target.port)) {
            problems += DocsProblem(
                "$loc.to",
                "Graph relation $id target port ${target.port} does not match ${DocsGrammar.Key.pattern}.",
                ProblemSeverity.Warning,
            )
        }
        return target
    }

    private fun readHyperRelation(map: YamlNode.Mapping, id: String, loc: String): GraphRelation.Hyper? {
        if (profile == DocsProfile.PlanDag) {
            problems += DocsProblem(
                "$loc.participants",
                "Graph relation $id uses participants. Plan documents currently support binary from/to relations.",
            )
            return null
        }
        if (map.entries.containsKey("from") || map.entries.containsKey("to")) {
            problems += DocsProblem(loc, "Graph relation $id must choose participants or from/to.")
            return null
        }
        val rawKind = stringOf(map, "kind", loc, allowEmpty = false) ?: return null
        val kind = RelationKind.fromWire(rawKind)
        if (kind == null) {
            problems += DocsProblem("$loc.kind", "Graph relation $id has unsupported kind $rawKind.")
            return null
        }
        val rawParticipants = map.entries["participants"] as? YamlNode.Sequence
        if (rawParticipants == null) {
            problems += DocsProblem("$loc.participants", "Graph relation $id participants must be a list.")
            return null
        }
        val participants = parseParticipants(rawParticipants.items, id, loc)
        if (participants.size < 2 || participants.none { (it.document ?: owner) == owner }) {
            problems += DocsProblem(
                "$loc.participants",
                "Graph relation $id must have at least two participants and include its owning document.",
            )
            return null
        }
        return GraphRelation.Hyper(id, kind, participants)
    }

    private fun parseParticipants(items: List<YamlNode>, id: String, loc: String): List<Participant> {
        val seenPositions = linkedSetOf<String>()
        return items.mapIndexedNotNull { idx, raw ->
            val pLoc = "$loc.participants[$idx]"
            val map = raw as? YamlNode.Mapping
            if (map == null) {
                problems += DocsProblem(pLoc, "$pLoc must be a mapping.")
                return@mapIndexedNotNull null
            }
            val doc = if (map.entries.containsKey("document")) stringOf(map, "document", pLoc, false) else null
            val port = stringOf(map, "port", pLoc, allowEmpty = false) ?: return@mapIndexedNotNull null
            val role = stringOf(map, "role", pLoc, allowEmpty = false) ?: return@mapIndexedNotNull null
            val ordinalNode = map.entries["ordinal"]
            val ordinal = when (ordinalNode) {
                null -> 0

                is YamlNode.Whole -> if (ordinalNode.value in 0..Int.MAX_VALUE) {
                    ordinalNode.value.toInt()
                } else {
                    problems += DocsProblem("$pLoc.ordinal", "Graph relation $id has invalid role ordinal.")
                    return@mapIndexedNotNull null
                }

                else -> {
                    problems += DocsProblem("$pLoc.ordinal", "Graph relation $id has invalid role ordinal.")
                    return@mapIndexedNotNull null
                }
            }
            val pos = "$role:$ordinal"
            if (!seenPositions.add(pos)) {
                problems += DocsProblem("$pLoc.ordinal", "Graph relation $id has duplicate role ordinal $pos.")
            }
            Participant(doc, port, role, ordinal)
        }
    }

    private fun checkKeyShape(path: String, value: String, label: String) {
        if (DocsGrammar.validKey(value)) return
        val severity = if (profile == DocsProfile.PlanDag) ProblemSeverity.Error else ProblemSeverity.Warning
        problems += DocsProblem(
            path,
            "$path must be a $label matching ${DocsGrammar.Key.pattern}.",
            severity,
        )
    }

    private fun sequenceOf(map: YamlNode.Mapping, field: String): List<YamlNode>? {
        val node = map.entries[field] as? YamlNode.Sequence
        if (node == null) problems += DocsProblem("reaktor_graph.$field", "reaktor_graph.$field must be a list.")
        return node?.items
    }

    private fun stringOf(map: YamlNode.Mapping, field: String, loc: String, allowEmpty: Boolean): String? {
        val node = map.entries[field]
        if (node !is YamlNode.Text || (!allowEmpty && node.value.isBlank())) {
            val expected = if (allowEmpty) "a string" else "a nonblank string"
            problems += DocsProblem("$loc.$field", "$loc.$field must be $expected.")
            return null
        }
        return node.value
    }
}
