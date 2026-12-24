package dev.shibasis.reaktor.blueprint.canvas.sculpt

import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Pin
import dev.shibasis.reaktor.blueprint.canvas.BlueprintType
import dev.shibasis.reaktor.blueprint.canvas.GraphPresentation
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphMesh
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphStroker

/** The cards of a map whose zoom changes sizes only: bodies and ports in the shared mesh, titles and print above. */
internal class SculptedCards(
    pen: SurfaceGraphStroker,
    palette: SculptPalette,
    ink: SculptInk,
    type: BlueprintType,
    measure: (String, TextStyle, Float, Int) -> TextLayoutResult,
) {
    private val body = CardSculptor(pen, palette)
    private val ports = PortSculptor(pen, palette)
    val print = SculptPrint(type, ink, measure)
    val titles = SculptTitles(type, ink.strong, measure)
    val box = SculptBox()

    /** Draws the card at [box]. A card partly under another one keeps its body and gives up its ports. */
    fun draw(mesh: SurfaceGraphMesh, card: Card, look: BlueprintCardLook, lit: Pin?, under: Boolean) {
        body.draw(mesh, look, box)
        if (under) return
        if (box.width < GraphPresentation.PortCard) return ports.strips(mesh, card, look, box, lit)
        ports.draw(mesh, card, look, box, lit)
    }
}

/** Which cards an opened card covers. Opened cards come last, so they lie over their neighbours without moving them. */
internal class CardCover(cards: Array<Card>, looks: List<BlueprintCardLook?>) {
    private val part = HashMap<Int, List<Int>>()
    private val whole = BooleanArray(cards.size)

    init {
        for (top in cards.indices) {
            if (looks.getOrNull(top)?.rows.isNullOrEmpty()) continue
            for (low in 0 until top) if (overlaps(cards[low], cards[top])) {
                part[low] = over(low) + top
                whole[low] = whole[low] || holds(cards[top], cards[low])
            }
        }
    }

    fun touches(card: Int): Boolean = card in part

    /** The opened cards that lie over a part of this one. */
    fun over(card: Int): List<Int> = part[card].orEmpty()

    fun hides(card: Int): Boolean = whole.getOrElse(card) { false }

    private fun overlaps(low: Card, top: Card): Boolean =
        low.x < top.x + top.width && top.x < low.x + low.width &&
            low.y < top.y + top.height && top.y < low.y + low.height

    private fun holds(top: Card, low: Card): Boolean =
        low.x >= top.x && low.x + low.width <= top.x + top.width &&
            low.y >= top.y && low.y + low.height <= top.y + top.height
}
