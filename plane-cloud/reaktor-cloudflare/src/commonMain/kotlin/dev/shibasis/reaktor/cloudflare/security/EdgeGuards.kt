package dev.shibasis.reaktor.cloudflare.security

/**
 * Bounds Hybrid Logical Clock (HLC) wall-time drift on incoming sync operations so a skewed or
 * adversarial client cannot advance an account's clock arbitrarily far into the future.
 */
class SyncClockGuard(
    val maxFutureDriftMillis: Long = DEFAULT_MAX_FUTURE_DRIFT_MILLIS,
    val maxPastDriftMillis: Long? = null,
) {
    init {
        require(maxFutureDriftMillis >= 0L) { "maxFutureDriftMillis must be non-negative" }
        require(maxPastDriftMillis == null || maxPastDriftMillis >= 0L) {
            "maxPastDriftMillis must be non-negative"
        }
    }

    fun parseAndValidateHlcWallMillis(hlc: String, serverNowMillis: Long): Long {
        val wallMs = parseHlcWallMillis(hlc)
            ?: throw IllegalArgumentException("Malformed HLC timestamp")
        require(wallMs - serverNowMillis <= maxFutureDriftMillis) {
            "HLC wall clock drift (${wallMs - serverNowMillis}ms) exceeds max future drift (${maxFutureDriftMillis}ms)"
        }
        if (maxPastDriftMillis != null) {
            val pastDrift = serverNowMillis - wallMs
            require(pastDrift <= maxPastDriftMillis) {
                "HLC wall clock drift (${pastDrift}ms past) exceeds max past drift (${maxPastDriftMillis}ms)"
            }
        }
        return wallMs
    }

    companion object {
        const val DEFAULT_MAX_FUTURE_DRIFT_MILLIS: Long = 5L * 60L * 1000L
        private const val WALL_DIGITS = 15
        private const val COUNTER_DIGITS = 6
        private const val SEPARATOR = '.'

        fun parseHlcWallMillis(text: String): Long? {
            val first = text.indexOf(SEPARATOR)
            val second = text.indexOf(SEPARATOR, first + 1)
            if (first != WALL_DIGITS || second != WALL_DIGITS + 1 + COUNTER_DIGITS) return null
            val wall = text.substring(0, first).toLongOrNull()?.takeIf { it >= 0L } ?: return null
            val counter = text.substring(first + 1, second).toIntOrNull()?.takeIf { it in 0..999_999 } ?: return null
            val node = text.substring(second + 1)
            return if (node.isNotEmpty() && counter >= 0) wall else null
        }
    }
}

/**
 * Fail-closed JWT audience policy rejecting empty or blank-only audience lists.
 */
object JwtAudienceGuard {
    fun normalizeRequired(audiences: Collection<String>): List<String> {
        val normalized = audiences.map(String::trim).filter(String::isNotEmpty).distinct()
        require(normalized.isNotEmpty()) {
            "JWT verification requires at least one non-blank expected audience"
        }
        return normalized
    }

    fun matches(tokenAudiences: Collection<String>, expectedAudiences: Collection<String>): Boolean {
        val expected = expectedAudiences.map(String::trim).filter(String::isNotEmpty)
        if (expected.isEmpty()) return false
        return tokenAudiences.any { it in expected }
    }
}
