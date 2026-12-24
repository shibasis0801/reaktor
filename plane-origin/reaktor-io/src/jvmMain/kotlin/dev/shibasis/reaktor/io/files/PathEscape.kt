package dev.shibasis.reaktor.io.files

/** Refusal raised when a caller-supplied name would land outside the root it was resolved against. */
class PathEscape(message: String) : IllegalArgumentException(message)
