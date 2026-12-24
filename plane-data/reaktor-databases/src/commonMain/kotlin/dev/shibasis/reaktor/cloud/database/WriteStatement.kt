package dev.shibasis.reaktor.cloud.database

interface WriteStatement {
    val statement: String
    val maxRows: Int
    val timeoutMillis: Long

    /**
     * Statements an executor prepares and binds instead of running [statement] as a script. When present, [statement]
     * is their [TypedWrite.text], so the admission that binds one binds both.
     */
    val typed: TypedWrite? get() = null
}
