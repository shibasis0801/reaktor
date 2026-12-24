package dev.shibasis.reaktor.remote.protocol

/** A byte grant can cover several items or part of an item. */
data class Credit(val deltaBytes: Long) {
    init {
        require(deltaBytes in 1..0xFFFFFFFFL)
    }

    fun encode(): ByteArray = ByteArray(BYTES).also { WireBytes.put32(it, 0, deltaBytes.toInt()) }

    companion object {
        internal const val BYTES = 8

        fun decode(bytes: ByteArray): Credit {
            require(bytes.size == BYTES && WireBytes.i32(bytes, 4) == 0) { "Invalid CREDIT reserved bytes" }
            return Credit(WireBytes.u32(bytes, 0))
        }
    }
}

class CreditWindow(val byteLimit: Int = 256 * 1024, val itemLimit: Int = 64) {
    private val pending = ArrayDeque<OutstandingItem>()
    var availableBytes: Int = byteLimit
        private set
    val availableItems: Int get() = itemLimit - pending.size

    init {
        require(byteLimit > 0 && itemLimit > 0)
    }

    fun tryConsume(bytes: Int): Boolean {
        require(bytes >= 0)
        val charge = bytes.coerceAtLeast(1)
        if (charge > availableBytes || availableItems == 0) return false
        pending.addLast(OutstandingItem(bytes, charge))
        availableBytes -= charge
        return true
    }

    fun grant(credit: Credit) {
        require(credit.deltaBytes <= (byteLimit - availableBytes).toLong()) { "Credit exceeds outstanding bytes" }
        val bytes = credit.deltaBytes.toInt()
        var remaining = bytes
        while (remaining > 0) {
            val item = pending.first()
            val returned = minOf(remaining, item.charged)
            item.charged -= returned
            remaining -= returned
            if (item.charged == 0) pending.removeFirst()
        }
        availableBytes += bytes
    }

    fun acknowledgeItems(items: Int = 1) {
        grant(prefixCredit(items))
    }

    internal fun release(bytes: Int, items: Int): Credit {
        val credit = prefixCredit(items)
        val payload = (0 until items).sumOf { pending[it].payloadBytes }
        require(bytes == payload) { "Acknowledgement must cover the first outstanding items" }
        grant(credit)
        return credit
    }

    private fun prefixCredit(items: Int): Credit {
        require(items in 1..pending.size) { "Item credit exceeds outstanding items" }
        return Credit((0 until items).sumOf { pending[it].charged.toLong() })
    }

    private class OutstandingItem(val payloadBytes: Int, var charged: Int)
}

data class GoAway(val lastCallId: Int, val reason: Int, val epoch: Long) {
    fun encode(): ByteArray = ByteArray(BYTES).also {
        WireBytes.put32(it, 0, lastCallId)
        WireBytes.put32(it, 4, reason)
        WireBytes.put64(it, 8, epoch)
    }

    companion object {
        internal const val BYTES = 16

        fun decode(bytes: ByteArray): GoAway {
            require(bytes.size == BYTES)
            return GoAway(WireBytes.i32(bytes, 0), WireBytes.i32(bytes, 4), WireBytes.i64(bytes, 8))
        }
    }
}
