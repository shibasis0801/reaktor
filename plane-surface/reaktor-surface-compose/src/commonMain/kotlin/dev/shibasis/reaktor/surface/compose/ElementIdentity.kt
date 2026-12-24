package dev.shibasis.reaktor.surface.compose

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import dev.shibasis.reaktor.surface.target.SourceAnchor

/** Canonical property name read by inspectors capturing Compose semantics. */
const val REAKTOR_ELEMENT_ID_PROPERTY: String = "ReaktorElementId"

/** Canonical semantics property name carrying a serialized [SourceAnchor]. */
const val REAKTOR_SOURCE_ANCHOR_PROPERTY: String = "ReaktorSourceAnchor"

/**
 * Canonical Compose semantics key for a control's stable authored identity.
 *
 * Every module in Reaktor that tags or reads element identities MUST share this
 * single key instance because [SemanticsPropertyKey] uses reference equality.
 */
val ReaktorElementIdKey: SemanticsPropertyKey<String> =
    SemanticsPropertyKey(REAKTOR_ELEMENT_ID_PROPERTY)

/** Canonical Compose semantics key carrying a control's [SourceAnchor.canonicalId]. */
val ReaktorSourceAnchorKey: SemanticsPropertyKey<String> =
    SemanticsPropertyKey(REAKTOR_SOURCE_ANCHOR_PROPERTY)

var SemanticsPropertyReceiver.reaktorElementId: String by ReaktorElementIdKey

var SemanticsPropertyReceiver.reaktorSourceAnchor: String by ReaktorSourceAnchorKey

internal data class ElementIdTag(val id: String) : Modifier.Element

internal data class SourceAnchorTag(val anchor: SourceAnchor) : Modifier.Element

/** Tag this control with its stable authored identity for Studio, Self, and Device inspection. */
fun Modifier.reaktorElement(id: String): Modifier {
    require(id.isNotBlank()) { "An element identity cannot be blank" }
    return then(ElementIdTag(id)).semantics { reaktorElementId = id }
}

/** Attach a portable [SourceAnchor] readable by both Studio and Compose semantics inspectors. */
fun Modifier.sourceAnchor(anchor: SourceAnchor): Modifier =
    then(SourceAnchorTag(anchor)).semantics { reaktorSourceAnchor = anchor.canonicalId }

/** Read an authored identity tagged via [reaktorElement] directly from a modifier chain. */
fun Modifier.findReaktorElementId(): String? =
    foldIn(null as String?) { found, element -> found ?: (element as? ElementIdTag)?.id }

/** Read a [SourceAnchor] attached via [sourceAnchor] directly from a modifier chain. */
fun Modifier.findSourceAnchor(): SourceAnchor? =
    foldIn(null as SourceAnchor?) { found, element -> found ?: (element as? SourceAnchorTag)?.anchor }
