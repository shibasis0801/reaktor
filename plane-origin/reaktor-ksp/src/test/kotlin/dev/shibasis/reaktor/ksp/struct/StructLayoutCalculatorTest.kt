package dev.shibasis.reaktor.ksp.struct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class StructLayoutCalculatorTest {
    @Test
    fun finalizeLayoutAlignsFieldsAndComputesPresenceBitmap() {
        val shape = ComputedShape(
            name = "sample.Record",
            fields = mutableListOf(
                LayoutField("flag", KspSlotKind.BOOL, presence = 1),
                LayoutField("timestamp", KspSlotKind.I64),
                LayoutField("count", KspSlotKind.I32, presence = 2),
            ),
        )

        StructLayoutCalculator.finalizeLayout(shape, listOf(shape))

        assertEquals(8, shape.alignment)
        assertEquals(0, shape.fieldOffset("timestamp"))
        assertEquals(8, shape.fieldOffset("count"))
        assertEquals(12, shape.fieldOffset("flag"))
        assertEquals(2, shape.optionalCount)
        assertEquals(13, shape.presenceOffset)
        assertEquals(16, shape.rowSize)
        assertTrue((shape.flags and StructWireSpec.SFLAG_NO_HEAP_REFS) != 0)
        assertEquals(listOf("count", "flag", "timestamp"), shape.fields.map { it.name })
    }

    @Test
    fun computeFingerprintIncludesReachableUnionShapes() {
        val branchA = ComputedShape("sample.BranchA", fields = mutableListOf(LayoutField("code", KspSlotKind.I32)))
        val branchB = ComputedShape("sample.BranchB", fields = mutableListOf(LayoutField("code", KspSlotKind.I64)))
        val rootA = ComputedShape(
            "sample.Envelope",
            fields = mutableListOf(LayoutField("payload", KspSlotKind.ARRAY, elemKind = KspSlotKind.UNION, aux = 2)),
        )
        val rootB = ComputedShape(
            "sample.Envelope",
            fields = mutableListOf(LayoutField("payload", KspSlotKind.ARRAY, elemKind = KspSlotKind.UNION, aux = 2)),
        )

        val shapesA = listOf(rootA, branchA)
        val shapesB = listOf(rootB, branchB)
        StructLayoutCalculator.finalizeLayout(branchA, shapesA)
        StructLayoutCalculator.finalizeLayout(rootA, shapesA)
        StructLayoutCalculator.finalizeLayout(branchB, shapesB)
        StructLayoutCalculator.finalizeLayout(rootB, shapesB)

        val fpA = StructLayoutCalculator.computeFingerprint(shapesA, rootShapeId = 1)
        val fpB = StructLayoutCalculator.computeFingerprint(shapesB, rootShapeId = 1)

        assertNotEquals(fpA, fpB, "Union target shape changes must alter root fingerprint")
        assertEquals(18, StructLayoutCalculator.hexU64(fpA).length)
    }

    @Test
    fun nestedStructWithStringClearsNoHeapRefsFlag() {
        val inner = ComputedShape("sample.Inner", fields = mutableListOf(LayoutField("label", KspSlotKind.STR)))
        val outer = ComputedShape("sample.Outer", fields = mutableListOf(LayoutField("inner", KspSlotKind.STRUCT, aux = 1)))
        val all = listOf(inner, outer)
        StructLayoutCalculator.finalizeLayout(inner, all)
        StructLayoutCalculator.finalizeLayout(outer, all)

        assertEquals(0, inner.flags and StructWireSpec.SFLAG_NO_HEAP_REFS)
        assertEquals(0, outer.flags and StructWireSpec.SFLAG_NO_HEAP_REFS)
    }

    @Test
    fun gpuLayoutEnforces16_64_256RowStrideWhileKeepingWireAlignBoundedAt64() {
        for (gpuAlign in listOf(16, 64, 256)) {
            val shape = ComputedShape(
                name = "GpuCluster$gpuAlign",
                gpuAlign = gpuAlign,
                fields = mutableListOf(
                    LayoutField("x", KspSlotKind.F32),
                    LayoutField("y", KspSlotKind.F32),
                    LayoutField("z", KspSlotKind.F32),
                    LayoutField("radius", KspSlotKind.F32),
                    LayoutField("flags", KspSlotKind.I32),
                ),
            )
            StructLayoutCalculator.finalizeLayout(shape, listOf(shape))
            assertTrue(shape.alignment <= 64, "Rev 4 wire alignment must stay <= 64")
            assertEquals(0, shape.rowSize % gpuAlign, "GPU rowSize must be a multiple of $gpuAlign")
            assertTrue(shape.rowSize >= 20)
            assertTrue((shape.flags and StructWireSpec.SFLAG_NO_HEAP_REFS) != 0)
        }
    }

    @Test
    fun gpuShaderEmitterProducesExactByteOffsetGlslAndWgsl() {
        val shape = ComputedShape(
            name = "InstanceBounds",
            gpuAlign = 16,
            fields = mutableListOf(
                LayoutField("cx", KspSlotKind.F32),
                LayoutField("cy", KspSlotKind.F32),
                LayoutField("cz", KspSlotKind.F32),
                LayoutField("radius", KspSlotKind.F32),
                LayoutField("lod", KspSlotKind.I32),
            ),
        )
        StructLayoutCalculator.finalizeLayout(shape, listOf(shape))
        assertEquals(32, shape.rowSize)
        val parsedFields = listOf("cx", "cy", "cz", "radius", "lod").map { n ->
            ParsedField(
                name = n,
                kotlinTypeStr = if (n == "lod") "Int" else "Float",
                nonNullKotlinTypeStr = if (n == "lod") "Int" else "Float",
                isMutable = false,
                isNullable = false,
                kind = if (n == "lod") KspSlotKind.I32 else KspSlotKind.F32,
            )
        }
        val glsl = dev.shibasis.reaktor.ksp.struct.emit.GpuShaderStructEmitter.renderGlsl(
            "InstanceBounds",
            parsedFields,
            shape,
            16,
            "STD430",
        )
        assertTrue("struct InstanceBounds {" in glsl)
        assertTrue("Row size: 32 bytes" in glsl)
        assertTrue("float cx; // @offset 0" in glsl)
        assertTrue("int lod; // @offset 16" in glsl)
        assertTrue("uint _pad0; // @offset 20" in glsl)
        assertTrue("layout(std430)" in glsl)

        val wgsl = dev.shibasis.reaktor.ksp.struct.emit.GpuShaderStructEmitter.renderWgsl(
            "InstanceBounds",
            parsedFields,
            shape,
            16,
        )
        assertTrue("struct InstanceBounds {" in wgsl)
        assertTrue("@align(16) @size(4) cx: f32" in wgsl)
        assertTrue("@size(4) lod: i32" in wgsl)
        assertTrue("Total stride: 32 bytes" in wgsl)
    }
}
