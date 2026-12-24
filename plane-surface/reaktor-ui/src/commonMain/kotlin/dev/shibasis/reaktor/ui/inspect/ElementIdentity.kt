package dev.shibasis.reaktor.ui.inspect

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import dev.shibasis.reaktor.surface.compose.REAKTOR_ELEMENT_ID_PROPERTY as CANONICAL_PROPERTY
import dev.shibasis.reaktor.surface.compose.ReaktorElementIdKey as CanonicalElementIdKey
import dev.shibasis.reaktor.surface.compose.reaktorElement as canonicalReaktorElement
import dev.shibasis.reaktor.surface.compose.reaktorElementId as canonicalElementId

/** Canonical semantics key re-exported from `reaktor-surface-compose` so reference equality holds. */
val ReaktorElementIdKey: SemanticsPropertyKey<String> = CanonicalElementIdKey

var SemanticsPropertyReceiver.reaktorElementId: String
    get() = error("SemanticsPropertyReceiver.reaktorElementId is write-only")
    set(value) {
        canonicalElementId = value
    }

/** Tag this control with its stable authored identity using the canonical semantics key. */
fun Modifier.reaktorElement(id: String): Modifier = canonicalReaktorElement(id)

/** The property name an inspector reading captured semantics looks for. */
const val REAKTOR_ELEMENT_ID_PROPERTY: String = CANONICAL_PROPERTY
