package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.graph.Reaktor
import dev.shibasis.reaktor.graph.core.Graph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class ActorBenchmarkTest {

    private sealed interface BenchMsg {
        data class Inc(val delta: Int) : BenchMsg
        data class Barrier(val reply: Reply<Long>) : BenchMsg
    }

    private data class LegacyEnvelope(
        val msg: BenchMsg,
        val ask: CompletableDeferred<Long>? = null,
    )

    private abstract class LegacyActorStub {
        private var total = 0L
        open suspend fun receive(message: BenchMsg) {
            when (message) {
                is BenchMsg.Inc -> total += message.delta
                is BenchMsg.Barrier -> message.reply.complete(total)
            }
        }
    }

    private fun legacyUuid(name: String): Uuid {
        var first = -3750763034362895579L
        var second = 1099511628211L
        val input = "reaktor.actor:$name"
        input.forEach { char ->
            val code = char.code.toLong()
            first = (first xor code) * 1099511628211L
            second = (second xor (code + -7046029254386353131L)) * -4417276706812531889L
        }
        val raw = first.toULong().toString(16).padStart(16, '0') +
            second.toULong().toString(16).padStart(16, '0')
        val chars = raw.toCharArray()
        chars[12] = '5'
        chars[16] = "89ab"[chars[16].digitToInt(16) and 3]
        val hex = chars.concatToString()
        return Uuid.parse(
            "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
                "${hex.substring(16, 20)}-${hex.substring(20, 32)}"
        )
    }

    private fun median(values: DoubleArray): Double {
        val sorted = values.sortedArray()
        return sorted[sorted.size / 2]
    }

    @Test
    fun benchmarkActorCorePaths() = runBlocking {
        Reaktor.web()
        val graph = Graph(dispatcher = Dispatchers.Default)
        val key = actorKey<BenchMsg>("bench.counter")
        val actor = graph.provides(key) { g ->
            object : ActorNode<BenchMsg>(g, key, MailboxPolicy(capacity = 4096)) {
                private var total = 0L
                override suspend fun receive(message: BenchMsg) {
                    when (message) {
                        is BenchMsg.Inc -> total += message.delta
                        is BenchMsg.Barrier -> message.reply.complete(total)
                    }
                }
            }
        }

        // 1. Bare Channel<BenchMsg> floor (no wrapper, no supervision, no signals, no metrics)
        val bareCh = Channel<BenchMsg>(4096)
        val bareJob = launch(Dispatchers.Default.limitedParallelism(1)) {
            var total = 0L
            for (msg in bareCh) {
                when (msg) {
                    is BenchMsg.Inc -> total += msg.delta
                    is BenchMsg.Barrier -> msg.reply.complete(total)
                }
            }
        }

        // 2. Legacy ActorNode loop baseline (pre-refactor: Channel<Envelope> + virtual suspend receive + try/catch)
        val legacyStub = object : LegacyActorStub() {}
        val legacyCh = Channel<LegacyEnvelope>(4096)
        val legacyJob = launch(Dispatchers.Default.limitedParallelism(1)) {
            for (env in legacyCh) {
                try {
                    legacyStub.receive(env.msg)
                } catch (error: Throwable) {
                    env.ask?.completeExceptionally(error)
                }
            }
        }

        try {
            val inc = BenchMsg.Inc(1)
            val burstN = 100_000
            val rounds = 7

            // Warmup all three paths
            repeat(3) {
                repeat(20_000) { bareCh.send(inc) }
                val wb = CompletableDeferred<Long>()
                bareCh.send(BenchMsg.Barrier(Reply(wb)))
                wb.await()

                repeat(20_000) { legacyCh.send(LegacyEnvelope(inc)) }
                val wl = CompletableDeferred<Long>()
                legacyCh.send(LegacyEnvelope(BenchMsg.Barrier(Reply(wl)), wl))
                wl.await()

                repeat(20_000) { actor.send(inc) }
                actor.ask<Long>(5.seconds) { BenchMsg.Barrier(it) }
            }

            val bareSamples = DoubleArray(rounds)
            val legacySamples = DoubleArray(rounds)
            val optSamples = DoubleArray(rounds)

            var expectedBare = 60_000L
            var expectedLegacy = 60_000L
            var expectedOpt = 60_000L

            for (r in 0 until rounds) {
                // Bare channel floor
                val tB0 = System.nanoTime()
                repeat(burstN) { bareCh.send(inc) }
                val doneB = CompletableDeferred<Long>()
                bareCh.send(BenchMsg.Barrier(Reply(doneB)))
                expectedBare += burstN
                assertEquals(expectedBare, doneB.await())
                bareSamples[r] = (System.nanoTime() - tB0).toDouble() / burstN

                // Legacy ActorNode baseline
                val tL0 = System.nanoTime()
                repeat(burstN) { legacyCh.send(LegacyEnvelope(inc)) }
                val doneL = CompletableDeferred<Long>()
                legacyCh.send(LegacyEnvelope(BenchMsg.Barrier(Reply(doneL)), doneL))
                expectedLegacy += burstN
                assertEquals(expectedLegacy, doneL.await())
                legacySamples[r] = (System.nanoTime() - tL0).toDouble() / burstN

                // Optimized ActorNode
                val tO0 = System.nanoTime()
                repeat(burstN) { actor.send(inc) }
                val sum = actor.ask<Long>(10.seconds) { BenchMsg.Barrier(it) }
                expectedOpt += burstN
                assertEquals(expectedOpt, sum)
                optSamples[r] = (System.nanoTime() - tO0).toDouble() / burstN
            }

            val bareMedNs = median(bareSamples)
            val legacyMedNs = median(legacySamples)
            val optMedNs = median(optSamples)
            val sendsPerSec = 1e9 / optMedNs

            // Ping-pong ask round-trip latency (bounded 30s vs Duration.INFINITE fast path)
            val askN = 10_000
            repeat(2_000) { actor.ask<Long>(5.seconds) { BenchMsg.Barrier(it) } }
            repeat(2_000) { actor.ask<Long>(Duration.INFINITE) { BenchMsg.Barrier(it) } }

            val askTimedSamples = DoubleArray(rounds)
            val askInfSamples = DoubleArray(rounds)
            var last = 0L
            for (r in 0 until rounds) {
                val t1 = System.nanoTime()
                repeat(askN) { last = actor.ask<Long>(30.seconds) { BenchMsg.Barrier(it) } }
                askTimedSamples[r] = (System.nanoTime() - t1).toDouble() / askN

                val t2 = System.nanoTime()
                repeat(askN) { last = actor.ask<Long>(Duration.INFINITE) { BenchMsg.Barrier(it) } }
                askInfSamples[r] = (System.nanoTime() - t2).toDouble() / askN
            }
            assertEquals(expectedOpt, last)
            val askTimedMedNs = median(askTimedSamples)
            val askInfMedNs = median(askInfSamples)

            // Bitwise stableActorUuid vs legacy string-hex UUID
            val uuidN = 200_000
            val sample = "chat/room/01938a4f-7b2c-71a0-8e33-4a91bc8f0012"
            repeat(50_000) {
                legacyUuid(sample)
                stableActorUuid(sample)
            }
            val uuidLegacySamples = DoubleArray(rounds)
            val uuidFastSamples = DoubleArray(rounds)
            var sink = 0L
            for (r in 0 until rounds) {
                val t3 = System.nanoTime()
                repeat(uuidN) { sink = sink xor legacyUuid(sample).hashCode().toLong() }
                uuidLegacySamples[r] = (System.nanoTime() - t3).toDouble() / uuidN

                val t4 = System.nanoTime()
                repeat(uuidN) { sink = sink xor stableActorUuid(sample).hashCode().toLong() }
                uuidFastSamples[r] = (System.nanoTime() - t4).toDouble() / uuidN
            }
            val uuidLegacyMedNs = median(uuidLegacySamples)
            val uuidFastMedNs = median(uuidFastSamples)

            println(
                "ACTOR_BENCH bare_burst_ns=${"%.1f".format(bareMedNs)} " +
                    "legacy_burst_ns=${"%.1f".format(legacyMedNs)} " +
                    "opt_burst_ns=${"%.1f".format(optMedNs)} " +
                    "burst_msgs_per_sec=${"%.0f".format(sendsPerSec)} " +
                    "ask_timed_ns=${"%.1f".format(askTimedMedNs)} " +
                    "ask_inf_ns=${"%.1f".format(askInfMedNs)} " +
                    "uuid_legacy_ns=${"%.1f".format(uuidLegacyMedNs)} " +
                    "uuid_fast_ns=${"%.1f".format(uuidFastMedNs)} " +
                    "uuid_speedup=${"%.2f".format(uuidLegacyMedNs / uuidFastMedNs)}x " +
                    "turns=${actor.metrics.turnsCompleted} sink=${sink and 1}"
            )
            assertTrue(actor.metrics.turnsCompleted >= expectedOpt)
        } finally {
            bareCh.close()
            bareJob.cancel()
            legacyCh.close()
            legacyJob.cancel()
            graph.close()
        }
    }
}
