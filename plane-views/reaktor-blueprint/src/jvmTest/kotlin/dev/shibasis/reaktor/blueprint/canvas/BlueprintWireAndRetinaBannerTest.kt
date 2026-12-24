@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package dev.shibasis.reaktor.blueprint.canvas

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import dev.shibasis.reaktor.blueprint.Blueprint
import dev.shibasis.reaktor.blueprint.BlueprintCardLook
import dev.shibasis.reaktor.blueprint.BlueprintCanvas
import dev.shibasis.reaktor.blueprint.BlueprintFace
import dev.shibasis.reaktor.blueprint.BlueprintFrameLook
import dev.shibasis.reaktor.blueprint.BlueprintLayout
import dev.shibasis.reaktor.blueprint.Card
import dev.shibasis.reaktor.blueprint.Frame
import dev.shibasis.reaktor.blueprint.Link
import dev.shibasis.reaktor.blueprint.LinkKind
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphEngine
import dev.shibasis.reaktor.blueprint.product.SurfaceGraphSymbol
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalDensity
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalMode
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalSurface
import dev.shibasis.reaktor.ui.machinesignal.MachineSignalVariant
import kotlinx.coroutines.Dispatchers
import javax.swing.SwingUtilities
import kotlin.jvm.internal.CallableReference
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BlueprintWireAndRetinaBannerTest {

    @Test
    fun retinaDensityAtNormalZoomDoesNotTriggerGroupBannersAndZoomedOutThresholdIsBelowPointFiveFive() {
        val card = Card("table-1", 24.0, 64.0, 260.0, 140.0, emptyList(), 0)
        val frame = Frame("schema-a", "public", 0.0, 0.0, 320.0, 230.0, setOf(card.id), emptyList(), false)
        val layout = BlueprintLayout("retina-banner", mapOf(card.id to card), listOf(frame), emptyList(), 400.0, 300.0)

        renderScene(layout, density = 2f) { canvas, painter, _, settle ->
            for (logicalZoom in listOf(1.0, 0.75, 0.56)) {
                edt { canvas.restore(60.0, 80.0, logicalZoom) }
                settle()
                assertFalse(
                    field(painter, "bannering") as Boolean,
                    "Retina (2x) must NOT draw opaque group banners at logical zoom=$logicalZoom",
                )
                assertNotNull(
                    invokeHeaderKey(painter, 0),
                    "World-space frame header must remain active at logical zoom=$logicalZoom on Retina",
                )
            }

            edt { canvas.restore(60.0, 140.0, 0.45) }
            settle()
            assertTrue(
                field(painter, "bannering") as Boolean,
                "Zoomed-out logical zoom (< 0.55) should enable group banners",
            )
            val bounds = painter.prepareFrameLabels(canvas.viewport(), androidx.compose.ui.geometry.Size(600f, 400f))
            val bannerRect = bounds.firstOrNull()
            if (bannerRect != null) {
                val screenCard = screenRect(card, canvas)
                assertFalse(
                    bannerRect.overlaps(screenCard),
                    "Zoomed-out banner $bannerRect must never overlap child card $screenCard",
                )
            }
        }
    }

    @Test
    fun stackedFramesAtZoomedOutScaleNeverPaintBannersOverCards() {
        val topCard = Card("top-table", 24.0, 56.0, 240.0, 120.0, emptyList(), 0)
        val bottomCard = Card("bottom-table", 24.0, 286.0, 240.0, 120.0, emptyList(), 0)
        val topFrame = Frame("f1", "auth", 0.0, 0.0, 300.0, 200.0, setOf(topCard.id), emptyList(), false)
        val bottomFrame = Frame("f2", "billing", 0.0, 230.0, 300.0, 200.0, setOf(bottomCard.id), emptyList(), false)
        val layout = BlueprintLayout(
            "stacked-banners",
            linkedMapOf(topCard.id to topCard, bottomCard.id to bottomCard),
            listOf(topFrame, bottomFrame),
            emptyList(),
            360.0,
            460.0,
        )

        renderScene(layout, density = 2f) { canvas, painter, _, settle ->
            edt { canvas.restore(80.0, 80.0, 0.42) }
            settle()
            assertTrue(field(painter, "bannering") as Boolean)
            val placed = painter.prepareFrameLabels(canvas.viewport(), androidx.compose.ui.geometry.Size(600f, 400f))
            val cardRects = layout.cards.values.map { screenRect(it, canvas) }
            placed.filterNotNull().forEach { banner ->
                cardRects.forEach { cardRect ->
                    assertFalse(
                        banner.overlaps(cardRect),
                        "Stacked frame banner $banner must not overlap card $cardRect",
                    )
                }
            }
        }
    }

    @Test
    fun focusedLitWiresRenderBehindCardsInsteadOfOverCardFaces() {
        val left = Card("left", 20.0, 120.0, 140.0, 90.0, emptyList(), 0)
        val middle = Card("middle", 240.0, 110.0, 220.0, 110.0, emptyList(), 0)
        val right = Card("right", 540.0, 120.0, 140.0, 90.0, emptyList(), 0)
        val crossing = Link(
            id = "lit-cross",
            from = left.id,
            to = right.id,
            fromPort = null,
            toPort = null,
            kind = LinkKind.Wire,
            members = listOf("lit-cross"),
            points = listOf(160.0 to 165.0, 540.0 to 165.0),
        )
        val layout = BlueprintLayout(
            "lit-behind-cards",
            linkedMapOf(left.id to left, middle.id to middle, right.id to right),
            emptyList(),
            listOf(crossing),
            720.0,
            340.0,
        )
        val brightWire = Color(0xFF0044FF)
        val cardFill = Color(0xFFF5F5F0)

        renderScene(
            layout = layout,
            density = 1f,
            mode = MachineSignalMode.Light,
            selected = left.id,
            linkStyle = { LinkStyle(brightWire, width = 6f, alpha = 1f, lifted = true) },
            cardFill = cardFill,
        ) { canvas, _, scene, settle ->
            edt { canvas.restore(40.0, 40.0, 1.0) }
            settle()
            val sampleX = (40.0 + middle.x + middle.width / 2.0).toInt()
            val sampleY = (40.0 + 165.0).toInt()
            var pixelArgb = 0
            edt {
                scene.render(9_000_000_000L).use { image ->
                    val bitmap = org.jetbrains.skia.Bitmap.makeFromImage(image)
                    pixelArgb = bitmap.getColor(sampleX, sampleY)
                }
            }
            val r = (pixelArgb ushr 16) and 0xFF
            val g = (pixelArgb ushr 8) and 0xFF
            val b = pixelArgb and 0xFF
            // If the bright blue wire (R=0, G=68, B=255) painted OVER the card face, red would drop near 0 and blue >> red.
            assertTrue(
                r > 160 && g > 160 && b > 160,
                "Expected card interior pixel at ($sampleX,$sampleY) to keep opaque card face instead of bright blue lit wire (got RGB=$r,$g,$b)",
            )
        }
    }

    private fun screenRect(card: Card, canvas: GraphCanvasState): Rect {
        val v = canvas.viewport()
        return Rect(
            (v.x + card.x * v.zoom).toFloat(),
            (v.y + card.y * v.zoom).toFloat(),
            (v.x + (card.x + card.width) * v.zoom).toFloat(),
            (v.y + (card.y + card.height) * v.zoom).toFloat(),
        )
    }

    private fun invokeHeaderKey(painter: BlueprintPainter, index: Int): Any? {
        val method = BlueprintPainter::class.java.getDeclaredMethod("headerKey", Int::class.javaPrimitiveType)
        method.isAccessible = true
        return method.invoke(painter, index)
    }

    private fun field(value: Any, name: String): Any? {
        val type = generateSequence(value.javaClass as Class<*>?) { it.superclass }
            .first { candidate -> candidate.declaredFields.any { it.name == name } }
        return type.getDeclaredField(name).let { it.isAccessible = true; it.get(value) }
    }

    private fun edt(action: () -> Unit) = SwingUtilities.invokeAndWait(action)

    private fun renderScene(
        layout: BlueprintLayout<String>,
        density: Float,
        mode: MachineSignalMode = MachineSignalMode.Dark,
        selected: String? = null,
        linkStyle: (Link) -> LinkStyle = { Blueprint.link(Color.Blue, false, false) },
        cardFill: Color? = null,
        body: (GraphCanvasState, BlueprintPainter, ImageComposeScene, () -> Unit) -> Unit,
    ) {
        val canvas = GraphCanvasState(.01..4.0)
        lateinit var scene: ImageComposeScene
        var time = 0L
        fun settle() = repeat(24) {
            edt { Snapshot.sendApplyNotifications(); scene.render(++time * 16_666_667L).close() }
            Thread.sleep(3)
        }
        edt {
            scene = ImageComposeScene((600 * density).toInt(), (400 * density).toInt(), Density(density), coroutineContext = Dispatchers.Unconfined) {
                MachineSignalSurface(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = mode) {
                    BlueprintCanvas(
                        layout = layout,
                        canvas = canvas,
                        highlight = emptySet(),
                        selected = selected,
                        linkStyle = linkStyle,
                        frameLook = { BlueprintFrameLook(SurfaceGraphSymbol, "${it.nodes.size} tables") },
                        cardLook = {
                            BlueprintCardLook(
                                tone = Color(0xFF4CA8C8),
                                icon = SurfaceGraphSymbol,
                                title = it.id,
                                subtitle = "",
                                face = BlueprintFace.Prose,
                                fill = cardFill,
                            )
                        },
                        onCardClick = {},
                        onLinkClick = {},
                        onPaneClick = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            settle()
            val painter = (canvas.reading as CallableReference).boundReceiver as BlueprintPainter
            body(canvas, painter, scene, ::settle)
        } finally {
            edt { scene.close() }
        }
    }
}
