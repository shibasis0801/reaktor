package dev.shibasis.reaktor.core.identity

import dev.shibasis.reaktor.core.backend.CoreKernel
import kotlin.uuid.Uuid

/**
 * Persisted identity uses two FNV lanes over the UTF-16 units of namespace followed by name.
 * Choose distinct, prefix-free namespaces ending in a colon. The UUID version bits are part of
 * the storage format. This is a non-cryptographic identifier, unsuitable for authentication.
 */
fun stableUuid(namespace: String, name: String): Uuid = CoreKernel.select().uuid(namespace, name)

/** The dotted property path a node is declared at, with a blank [parent] meaning the root. */
fun nodePath(parent: String, name: String): String {
    val trimmedParent = parent.trim('.')
    val trimmedName = name.trim('.')
    return when {
        trimmedParent.isEmpty() -> trimmedName
        trimmedName.isEmpty() -> trimmedParent
        else -> "$trimmedParent.$trimmedName"
    }
}

/** Definition identity depends only on the declared path, independent of installation order or activation. */
fun stableNodeId(parent: String, name: String): Uuid = CoreKernel.select().nodeId(parent, name)

/** Use an already stable [parent] here. Runtime activation IDs would make the child vary across builds. */
fun stableNodeId(parent: Uuid, name: String): Uuid = CoreKernel.select().nodeId(parent, name)
