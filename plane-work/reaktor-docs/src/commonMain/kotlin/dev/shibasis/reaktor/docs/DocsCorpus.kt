package dev.shibasis.reaktor.docs

object DocsCorpus {
    fun validate(
        graphs: Map<String, GraphDeclaration>,
        isPrivate: (String) -> Boolean = { it.startsWith("private/") },
    ): List<DocsProblem> {
        val portsByDoc = graphs.mapValues { (_, decl) -> decl.ports.mapTo(linkedSetOf()) { it.id } }
        val problems = mutableListOf<DocsProblem>()
        for ((docId, decl) in graphs.entries.sortedBy { it.key }) {
            val docPrivate = isPrivate(docId)
            for (relation in decl.relations) {
                validateRelation(docId, docPrivate, relation, portsByDoc, isPrivate, problems)
            }
        }
        return problems
    }

    private fun validateRelation(
        docId: String,
        docPrivate: Boolean,
        relation: GraphRelation,
        portsByDoc: Map<String, Set<String>>,
        isPrivate: (String) -> Boolean,
        problems: MutableList<DocsProblem>,
    ) {
        for (end in relationEndpoints(docId, relation)) {
            if (!docPrivate && isPrivate(end.document)) {
                val msg = "$docId:${relation.id}: public relationship targets private content " +
                    "${end.document}#${end.port}."
                problems += DocsProblem("$docId:${relation.id}", msg)
            }
            val targetPorts = portsByDoc[end.document]
            if (targetPorts == null || end.port !in targetPorts) {
                problems += DocsProblem(
                    "$docId:${relation.id}",
                    "$docId:${relation.id}: unknown graph endpoint ${end.document}#${end.port}.",
                )
            }
        }
    }

    private fun relationEndpoints(owner: String, relation: GraphRelation): List<Endpoint> = when (relation) {
        is GraphRelation.Binary -> {
            val source = Endpoint.parse(relation.from) ?: Endpoint(owner, relation.from)
            listOf(source, relation.to)
        }

        is GraphRelation.Hyper -> relation.participants.map { p ->
            Endpoint(p.document ?: owner, p.port)
        }
    }
}
