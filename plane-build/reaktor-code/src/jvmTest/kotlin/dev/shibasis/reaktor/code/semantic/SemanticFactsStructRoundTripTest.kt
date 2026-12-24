package dev.shibasis.reaktor.code.semantic

import dev.shibasis.reaktor.struct.wire.BlockVerifier
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SemanticFactsStructRoundTripTest {
    @Test
    fun segmentAndSnapshotRoundTripThroughMappedRstructInReaktorCode() {
        val segment = FactSegment(
            version = 1,
            provider = "kotlin-analysis",
            family = "jvm",
            path = "sample/Service.kt",
            digest = "abc123",
            addresses = listOf("kotlin:sample/Service@sample", "kotlin:sample/Service#ping()@sample"),
            file = FactFile(
                path = "sample/Service.kt",
                module = "sample",
                declarations = listOf(
                    FactDeclaration(address = 0, kind = "class", name = "Service", line = 1, column = 1, end = 5),
                    FactDeclaration(address = 1, kind = "function", name = "ping", line = 2, column = 5, end = 4, parent = 0),
                ),
                references = listOf(
                    FactReference(line = 3, column = 9, targets = listOf(1), parent = 0, flags = SemanticReference.Call),
                ),
            ),
        )
        val segBytes = SemanticFactSegmentStruct.encode(segment)
        assertTrue(BlockVerifier.verify(segBytes, verifyDigest = true).ok)
        val decodedSeg = assertNotNull(SemanticFactSegmentStruct.decode(segBytes, verifyDigest = true))
        assertEquals(segment.path, decodedSeg.path)
        assertEquals(2, decodedSeg.file.declarations.size)

        val file = SemanticFile(
            path = "sample/Service.kt",
            key = "sample/Service.kt",
            module = "sample",
            digest = "abc123",
            family = KotlinFamily.Jvm,
            declarations = listOf(
                SemanticDeclaration("kotlin:sample/Service@sample", "class", "Service", "sample/Service.kt", 1, 1, 5, null, null, null, emptyList(), emptyList(), emptyList()),
                SemanticDeclaration("kotlin:sample/Service#ping()@sample", "function", "ping", "sample/Service.kt", 2, 5, 4, "kotlin:sample/Service@sample", null, null, emptyList(), emptyList(), emptyList()),
            ),
            references = listOf(
                SemanticReference("sample/Service.kt", 3, 9, listOf("kotlin:sample/Service#ping()@sample"), "kotlin:sample/Service@sample", SemanticReference.Call),
            ),
        )
        val snapBytes = SemanticIndexStructCodec.encode(listOf(file))
        val dir = Files.createTempDirectory("reaktor-code-sem-")
        try {
            val snapPath = dir.resolve("semantic-index.rstruct")
            SemanticIndexStructCodec.writeAtomic(snapBytes, snapPath)
            val mapped = assertNotNull(SemanticIndexStructCodec.openMappedAuto(snapPath, verifyDigest = true))
            try {
                val index = SemanticIndex.fromMapped(mapped, SemanticStatus(1, 1, 0, 0, false, emptyList()), generation = 1L)
                assertTrue(index.isMapped)
                assertEquals(1, index.fileCount)
                assertEquals(1, index.named("ping").size)
                assertEquals(1, index.uses["kotlin:sample/Service#ping()@sample"]?.size)
            } finally {
                mapped.mapped.close()
            }
        } finally {
            Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
        }
    }
}
