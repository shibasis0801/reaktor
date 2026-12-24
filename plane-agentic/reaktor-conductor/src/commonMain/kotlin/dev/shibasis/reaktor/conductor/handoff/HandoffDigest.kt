package dev.shibasis.reaktor.conductor.handoff

import dev.shibasis.reaktor.core.digest.Sha256

internal fun sha256Hex(text: String): String = Sha256.hex(text)
