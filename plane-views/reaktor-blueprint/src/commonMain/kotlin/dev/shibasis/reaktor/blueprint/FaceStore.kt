package dev.shibasis.reaktor.blueprint

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.editor.Fold

fun interface CardFaceProvider {
    fun cardLook(card: Card): BlueprintCardLook?
}

fun interface FrameFaceProvider {
    fun frameLook(frame: Frame): BlueprintFrameLook
}

data class FaceSnapshot(
    val lookRev: Long,
    val cardLooks: List<BlueprintCardLook?>,
    val frameLooks: List<BlueprintFrameLook>,
)

/** An optional per-card key lets feeds change one face without evaluating unrelated providers. */
interface KeyedCardFaceProvider : CardFaceProvider {
    fun appearance(card: Card): Any?
}

/** Card order is presentation order. Reuse follows the stable ID even when that order changes. */
class FaceStore {
    private data class Face(
        val card: Card,
        val fold: Fold?,
        val appearance: Any?,
        val look: BlueprintCardLook?,
    )

    private var cachedLayoutKey: Any? = null
    private var cachedCards: List<Card> = emptyList()
    private var cachedFrames: List<Frame> = emptyList()
    private var cachedFolds: Map<String, Fold> = emptyMap()
    private var cachedPort: PinRef? = null
    private var cachedTints: Map<String, Long>? = null
    private var cachedSnapshot: FaceSnapshot? = null
    private var faces: Map<String, Face> = emptyMap()
    private var baseLooks: List<BlueprintCardLook?> = emptyList()

    var computations: Long = 0L
        private set

    fun invalidate() {
        cachedSnapshot = null
    }

    fun resolve(
        lookRev: Long,
        layoutKey: Any?,
        cards: List<Card>,
        frames: List<Frame>,
        cardProvider: CardFaceProvider,
        frameProvider: FrameFaceProvider,
        folds: Map<String, Fold> = emptyMap(),
        port: PinRef? = null,
        frameTints: Map<String, Long>? = null,
        foldCardLook: ((Card, Fold) -> BlueprintCardLook?)? = null,
    ): FaceSnapshot {
        val current = cachedSnapshot
        val compatible = current != null && cachedLayoutKey == layoutKey
        val sameRevision = compatible && current.lookRev == lookRev
        val reuseCards = sameRevision && cachedCards == cards && cachedFolds == folds
        val reuseFrames = sameRevision && cachedFrames == frames && cachedTints == frameTints
        if (current != null && reuseCards && reuseFrames && cachedPort == port) return current

        computations++
        if (!reuseCards) {
            val previous = if (compatible) faces else emptyMap()
            faces = cards.associate { card ->
                val fold = folds[card.id]
                val key = if (fold == null && cardProvider is KeyedCardFaceProvider) {
                    cardProvider.appearance(card)
                } else {
                    lookRev
                }
                val old = previous[card.id]
                val face = if (old != null && old.card == card && old.fold == fold && old.appearance == key) {
                    old
                } else {
                    val look = fold?.let { foldCardLook?.invoke(card, it) } ?: cardProvider.cardLook(card)
                    Face(card, fold, key, old?.look?.takeIf { it == look } ?: look)
                }
                card.id to face
            }
            baseLooks = cards.map { faces.getValue(it.id).look }
        }
        val resolvedCards = if (port == null) baseLooks else selectedPins(cards, port)
        val resolvedFrames = if (current != null && reuseFrames) current.frameLooks else
            computeFrameLooks(frames, frameProvider, frameTints)
        cachedLayoutKey = layoutKey
        cachedCards = cards
        cachedFrames = frames
        cachedFolds = folds
        cachedPort = port
        cachedTints = frameTints
        return FaceSnapshot(lookRev, resolvedCards, resolvedFrames).also { cachedSnapshot = it }
    }

    private fun selectedPins(cards: List<Card>, port: PinRef): List<BlueprintCardLook?> {
        val index = cards.indexOfFirst { it.id == port.card }
        val raw = baseLooks.getOrNull(index) ?: return baseLooks
        val card = cards[index]
        val pins = raw.pins.mapIndexed { pinIndex, pin ->
            pin?.copy(selected = card.pins.getOrNull(pinIndex)?.let { port.matches(card.id, it) } == true)
        }
        return baseLooks.toMutableList().also { it[index] = raw.copy(pins = pins) }
    }

    private fun computeFrameLooks(
        frames: List<Frame>,
        frameProvider: FrameFaceProvider,
        frameTints: Map<String, Long>?,
    ): List<BlueprintFrameLook> = frames.map { frame ->
        val look = frameProvider.frameLook(frame)
        val tint = frameTints?.get(frame.key)?.takeIf { it != 0L }
        if (tint == null) look else look.copy(lit = Color(tint.toInt()))
    }
}
