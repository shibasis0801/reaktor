package dev.shibasis.reaktor.surface.prototype

import dev.shibasis.reaktor.state.assertValid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class PrototypeBlueprintTest {

    @Test
    fun lifecycleStateMachineIsValid() {
        PrototypeLifecycle.assertValid()
    }

    @Test
    fun binaryWireCodecRoundTripsBlueprintsEventsAndLiterals() {
        val doc = BlueprintDocument(
            id = "onboarding-step-1",
            revision = 7L,
            root = BlueprintNode(
                id = "root",
                kind = "Column",
                style = BlueprintStyle(paddingDp = 16, spacingDp = 12, fillWidth = true),
                children = listOf(
                    BlueprintNode("title", "Text", mapOf("text" to "Welcome", "role" to "title")),
                    BlueprintNode("cta", "Button", mapOf("text" to "Continue"), action = "next"),
                ),
            ),
            tokens = mapOf("accent" to "#FF6B35"),
        )
        val encoded = PrototypeWireCodec.encodeBlueprint(doc)
        val decoded = PrototypeWireCodec.decodeBlueprint(encoded)
        assertEquals(doc, decoded)

        val event = BlueprintEvent("cta", "next", "tap")
        assertEquals(event, PrototypeWireCodec.decodeEvent(PrototypeWireCodec.encodeEvent(event)))

        val literals = listOf(
            LiveLiteralEntry("Sample.kt:12:5", LiteralKind.StringValue, "Save"),
            LiveLiteralEntry("Sample.kt:14:9", LiteralKind.IntValue, "24"),
        )
        assertEquals(literals, PrototypeWireCodec.decodeLiterals(PrototypeWireCodec.encodeLiterals(literals)))

        val tokenPatch = TokenPatch(
            themeId = "human-signal:dark",
            revision = 3L,
            tokens = mapOf("color.accent" to "#FF6B35", "space.md" to "16px"),
        )
        assertEquals(tokenPatch, PrototypeWireCodec.decodeTokenPatch(PrototypeWireCodec.encodeTokenPatch(tokenPatch)))
        val cssScript = tokenPatch.toCssVariablesScript()
        assertEquals(true, cssScript.contains("--surface-color-accent"))

        val matrix = PreviewMatrixSpec(
            previewId = "home",
            title = "Home",
            product = "bestbuds",
            states = listOf("Populated", "Empty"),
            themes = listOf("Light", "Dark"),
            devices = listOf("Phone", "Desktop"),
        )
        assertEquals(8, matrix.expand().size)
    }

    @Test
    fun prototypeSessionDispatchesBinaryEventsThroughLogicChannel() {
        var count = 0
        val logic = PrototypeLogicChannel { eventBytes ->
            val event = PrototypeWireCodec.decodeEvent(eventBytes)
            if (event.action == "increment") count++
            val updated = BlueprintDocument(
                id = "counter",
                revision = count.toLong(),
                root = BlueprintNode("label", "Text", mapOf("text" to "Count: $count")),
            )
            PrototypeWireCodec.encodeBlueprint(updated)
        }
        val session = PrototypeSession(logic)
        assertEquals(PrototypePhase.Idle, session.phase)

        session.mount(BlueprintDocument("counter", 0L, BlueprintNode("label", "Text", mapOf("text" to "Count: 0"))))
        assertEquals(PrototypePhase.Active, session.phase)

        val next = session.dispatch(BlueprintEvent("btn", "increment"))
        assertNotNull(next)
        assertEquals("Count: 1", next.root.fields["text"])
        val active = assertIs<PrototypeState.Active>(session.state.value)
        assertEquals(1L, active.eventCount)

        session.dispose()
        assertEquals(PrototypePhase.Disposed, session.phase)
    }
}
