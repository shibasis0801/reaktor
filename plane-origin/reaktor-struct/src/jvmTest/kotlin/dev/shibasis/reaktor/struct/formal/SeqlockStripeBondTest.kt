package dev.shibasis.reaktor.struct.formal

import dev.shibasis.reaktor.formal.Projection
import dev.shibasis.reaktor.struct.memory.alignUpInt
import dev.shibasis.reaktor.struct.spec.StructSpec
import java.io.File
import kotlin.test.Test

class SeqlockStripeBondTest {
    @Test
    fun projectionsMatchTheModel() {
        val trace = Projection("reaktor-struct", "SeqlockStripe")
        val source = File(System.getProperty("formal.root")).resolve("../plane-origin/reaktor-struct")
        val cpp = source.resolve("src/commonMain/cpp")
        val program = trace.output.resolve("stripe")
        val compiler = ProcessBuilder(
            "c++", "-std=c++23", "-I$cpp/include", "$cpp/abi/SharedBlock.cpp",
            "$source/formal/stripe.cpp", "-o", program.absolutePath,
        ).inheritIO().start()
        check(compiler.waitFor() == 0)
        val process = ProcessBuilder(program.absolutePath).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        process.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val (action, first, second) = line.split(' ')
                trace.record(action, """"wordA":$first,"wordB":$second""")
            }
        }
        check(process.waitFor() == 0)
        val sizes = listOf(0, 1, 7, 8, 9, 63, 64, 65, 4095, 4096, 4097)
        val wire = StructSpec.MAGIC_BYTES.map { it.toInt() } + listOf(
            StructSpec.MAJOR_VERSION, StructSpec.MINOR_VERSION, StructSpec.HDR_SIZE_BYTES,
        )
        trace.compare(wire + sizes.map { alignUpInt(it, StructSpec.ALIGN_UNIT) })
    }
}
