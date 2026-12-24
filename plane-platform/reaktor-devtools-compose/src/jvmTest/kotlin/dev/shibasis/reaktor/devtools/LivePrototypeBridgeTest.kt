package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.surface.compose.prototype.LiveLiteralStore
import dev.shibasis.reaktor.surface.compose.prototype.LiveReloadKeyRegistry
import dev.shibasis.reaktor.surface.compose.prototype.LiveTokenStore
import dev.shibasis.reaktor.surface.compose.target.StudioTarget
import dev.shibasis.reaktor.surface.prototype.BlueprintDocument
import dev.shibasis.reaktor.surface.prototype.BlueprintEvent
import dev.shibasis.reaktor.surface.prototype.BlueprintNode
import dev.shibasis.reaktor.surface.prototype.LiteralKind
import dev.shibasis.reaktor.surface.prototype.LiveLiteralEntry
import dev.shibasis.reaktor.surface.prototype.PrototypeLogicChannel
import dev.shibasis.reaktor.surface.prototype.PrototypePhase
import dev.shibasis.reaktor.surface.prototype.PrototypeSession
import dev.shibasis.reaktor.surface.prototype.PrototypeState
import dev.shibasis.reaktor.surface.prototype.PrototypeWireCodec
import dev.shibasis.reaktor.surface.prototype.TokenPatch
import kotlinx.coroutines.runBlocking
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LivePrototypeBridgeTest {

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun literalsHandlerAppliesSingleAndBinaryPatchAndClears() = runBlocking {
        LiveLiteralStore.clear()
        val handler = LivePrototypeBridge.literalsHandler()

        val setRes = handler.execute(
            AgentCommand(
                id = "c1",
                capability = LivePrototypeBridge.CAPABILITY_LITERALS,
                action = "set",
                arguments = mapOf(
                    "key" to "Home.kt:12:text",
                    "kind" to LiteralKind.StringValue.name,
                    "value" to "Hello Fast",
                ),
            ),
        )
        assertTrue(setRes.accepted, setRes.detail)
        assertEquals("Hello Fast", LiveLiteralStore.string("Home.kt:12:text", "fallback"))

        val patchBytes = PrototypeWireCodec.encodeLiterals(
            listOf(
                LiveLiteralEntry("Home.kt:15:pad", LiteralKind.FloatValue, "24.5"),
                LiveLiteralEntry("Home.kt:16:accent", LiteralKind.LongValue, "4279312947"),
            ),
        )
        val patchRes = handler.execute(
            AgentCommand(
                id = "c2",
                capability = LivePrototypeBridge.CAPABILITY_LITERALS,
                action = "patch",
                arguments = mapOf("bytesBase64" to Base64.encode(patchBytes)),
            ),
        )
        assertTrue(patchRes.accepted, patchRes.detail)
        assertEquals(24.5f, LiveLiteralStore.float("Home.kt:15:pad", 0f))
        assertEquals(4279312947L, LiveLiteralStore.long("Home.kt:16:accent", 0L))

        val clearRes = handler.execute(
            AgentCommand(
                id = "c3",
                capability = LivePrototypeBridge.CAPABILITY_LITERALS,
                action = "clear",
            ),
        )
        assertTrue(clearRes.accepted)
        assertEquals("fallback", LiveLiteralStore.string("Home.kt:12:text", "fallback"))
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun blueprintHandlerMountsBinaryFlowDispatchesEventsAndUnmounts() = runBlocking {
        val logic = PrototypeLogicChannel { eventBytes ->
            val event = PrototypeWireCodec.decodeEvent(eventBytes)
            val updated = BlueprintDocument(
                id = "flow.checkout",
                revision = 2L,
                root = BlueprintNode(
                    id = "status",
                    kind = "Text",
                    fields = mapOf("text" to "Handled ${event.action}"),
                ),
            )
            PrototypeWireCodec.encodeBlueprint(updated)
        }
        val session = PrototypeSession(logic)
        val handler = LivePrototypeBridge.blueprintHandler(session)

        val initial = BlueprintDocument(
            id = "flow.checkout",
            revision = 1L,
            root = BlueprintNode(
                id = "root",
                kind = "Column",
                children = listOf(
                    BlueprintNode(
                        id = "cta",
                        kind = "Button",
                        fields = mapOf("label" to "Pay"),
                        action = "submit",
                    ),
                ),
            ),
        )
        val mountRes = handler.execute(
            AgentCommand(
                id = "b1",
                capability = LivePrototypeBridge.CAPABILITY_BLUEPRINT,
                action = "mount",
                arguments = mapOf("bytesBase64" to Base64.encode(PrototypeWireCodec.encodeBlueprint(initial))),
            ),
        )
        assertTrue(mountRes.accepted, mountRes.detail)
        assertEquals(PrototypePhase.Active, session.phase)
        val mounted = assertIs<PrototypeState.Active>(session.state.value)
        assertEquals("flow.checkout", mounted.document.id)

        val next = session.dispatch(BlueprintEvent(nodeId = "cta", action = "submit"))
        assertEquals(2L, next?.revision)
        assertEquals("Handled submit", next?.root?.fields?.get("text"))

        val unmountRes = handler.execute(
            AgentCommand(
                id = "b2",
                capability = LivePrototypeBridge.CAPABILITY_BLUEPRINT,
                action = "unmount",
            ),
        )
        assertTrue(unmountRes.accepted)
        assertEquals(PrototypePhase.Idle, session.phase)
    }

    @Test
    fun overrideHandlerRejectsMissingArguments() = runBlocking {
        val target = StudioTarget(id = "test", name = "Test")
        val handler = LivePrototypeBridge.overrideHandler(target)
        val missingId = handler.execute(
            AgentCommand(
                id = "o1",
                capability = LivePrototypeBridge.CAPABILITY_OVERRIDE,
                action = "setField",
                arguments = mapOf("field" to "label", "value" to "Go"),
            ),
        )
        assertFalse(missingId.accepted)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun tokensHandlerAppliesSingleAndBinaryTokenPatchesAndClears() = runBlocking {
        LiveTokenStore.clear()
        val handler = LivePrototypeBridge.tokensHandler()

        val single = handler.execute(
            AgentCommand(
                id = "t1",
                capability = LivePrototypeBridge.CAPABILITY_TOKENS,
                action = "set",
                arguments = mapOf("themeId" to "hangar:dark", "name" to "accent", "value" to "#3388FF"),
            ),
        )
        assertTrue(single.accepted, single.detail)
        assertEquals(0xFF3388FFL, LiveTokenStore.colorArgb("hangar:dark", "accent", 0L))

        val patch = TokenPatch("hangar:dark", 4L, mapOf("spacing.card" to "16dp"))
        val batch = handler.execute(
            AgentCommand(
                id = "t2",
                capability = LivePrototypeBridge.CAPABILITY_TOKENS,
                action = "patch",
                arguments = mapOf("bytesBase64" to Base64.encode(PrototypeWireCodec.encodeTokenPatch(patch))),
            ),
        )
        assertTrue(batch.accepted, batch.detail)
        assertEquals(16f, LiveTokenStore.float("hangar:dark", "spacing.card", 0f))
        assertEquals(4L, LiveTokenStore.revisionOf("hangar:dark"))

        val clear = handler.execute(
            AgentCommand(
                id = "t3",
                capability = LivePrototypeBridge.CAPABILITY_TOKENS,
                action = "clear",
                arguments = mapOf("themeId" to "hangar:dark"),
            ),
        )
        assertTrue(clear.accepted)
        assertEquals(0f, LiveTokenStore.float("hangar:dark", "spacing.card", 0f))
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun dexHandlerValidatesHeaderAppliesPatchAndSelectivelyInvalidatesReloadKeys() = runBlocking {
        DeltaDexRegistry.clear()
        LiveReloadKeyRegistry.clear()
        try {
            LiveReloadKeyRegistry.enterGroup(101, "demo.ScreenA")
            LiveReloadKeyRegistry.enterGroup(202, "other.ScreenB")

            val handler = LivePrototypeBridge.dexHandler()
            val invalid = handler.execute(
                AgentCommand(
                    id = "d0",
                    capability = LivePrototypeBridge.CAPABILITY_DEX,
                    action = "apply",
                    arguments = mapOf("dexBase64" to Base64.encode(byteArrayOf(1, 2, 3, 4))),
                ),
            )
            assertFalse(invalid.accepted)

            DeltaDexRegistry.register { req ->
                DeltaDexPatchResult(
                    accepted = true,
                    revision = 1L,
                    loadedClasses = req.classNames.size,
                    invalidatedSymbols = 1,
                    detail = "Patched ${req.patchId}",
                )
            }
            val fakeDex = ByteArray(128).apply {
                this[0] = 0x64
                this[1] = 0x65
                this[2] = 0x78
                this[3] = 0x0A
            }
            val applied = handler.execute(
                AgentCommand(
                    id = "d1",
                    capability = LivePrototypeBridge.CAPABILITY_DEX,
                    action = "apply",
                    arguments = mapOf(
                        "patchId" to "hot-1",
                        "dexBase64" to Base64.encode(fakeDex),
                        "classes" to "demo.ScreenAKt",
                    ),
                ),
            )
            assertTrue(applied.accepted, applied.detail)
            assertEquals(1L, DeltaDexRegistry.currentRevision())
            assertEquals(1, LiveReloadKeyRegistry.epochFor("demo.ScreenA"))
            assertEquals(0, LiveReloadKeyRegistry.epochFor("other.ScreenB"))
        } finally {
            DeltaDexRegistry.register(null)
            DeltaDexRegistry.clear()
            LiveReloadKeyRegistry.clear()
        }
    }
}
