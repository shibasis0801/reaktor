package dev.shibasis.reaktor.auth.kernel

import kotlinx.serialization.Serializable

@Serializable
data class Capability(val group: String, val action: String, val path: List<String> = emptyList()) {
    fun implies(required: Capability): Boolean {
        val groupMatches = group == Everything || group == required.group
        return groupMatches && impliesAction(required.action)
    }

    fun impliesAction(requiredAction: String): Boolean = when (action) {
        Everything -> true
        Admin -> requiredAction != Everything
        Write -> requiredAction == Write || requiredAction == Read
        else -> action == requiredAction
    }

    fun covers(required: Capability): Boolean =
        implies(required) &&
            path.size <= required.path.size &&
            path.indices.all { path[it] == required.path[it] }

    /** Computes the monotone greatest-lower-bound capability covered by both `this` and [other]. */
    fun meet(other: Capability): Capability? {
        val narrowedGroup = meetGroup(other.group) ?: return null
        val narrowedAction = meetAction(other) ?: return null
        val narrowedPath = meetPath(other.path) ?: return null
        return Capability(narrowedGroup, narrowedAction, narrowedPath)
    }

    fun at(path: List<String>): Capability = copy(path = path)

    override fun toString(): String {
        val head = if (group == Everything && action == Everything) Everything else "$group:$action"
        return if (path.isEmpty()) head else "$head@${path.joinToString("/")}"
    }

    private fun meetGroup(otherGroup: String): String? = when {
        group == Everything -> otherGroup
        otherGroup == Everything -> group
        group == otherGroup -> group
        else -> null
    }

    private fun meetAction(other: Capability): String? = when {
        impliesAction(other.action) -> other.action
        other.impliesAction(action) -> action
        else -> null
    }

    private fun meetPath(otherPath: List<String>): List<String>? {
        val shorter = if (path.size <= otherPath.size) path else otherPath
        val longer = if (path.size <= otherPath.size) otherPath else path
        return if (shorter.indices.all { shorter[it] == longer[it] }) longer else null
    }

    companion object {
        const val Everything = "*"
        const val Read = "read"
        const val Write = "write"
        const val Admin = "admin"
        val Levels = listOf(Read, Write, Admin)

        fun parse(text: String): Capability? {
            val name = text.substringBefore('@').trim()
            val path = text.substringAfter('@', "").split('/').map(String::trim).filter(String::isNotEmpty)
            if (name == Everything) return Capability(Everything, Everything, path)
            val group = name.substringBefore(':', "").trim()
            val action = name.substringAfter(':', "").trim()
            return if (group.isBlank() || action.isBlank()) null else Capability(group, action, path)
        }
    }
}

fun Collection<Capability>.covers(required: String): Boolean =
    Capability.parse(required)?.let { wanted -> any { it.covers(wanted) } } == true
