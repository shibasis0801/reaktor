package dev.shibasis.reaktor.hitl.otp

import dev.shibasis.reaktor.hitl.model.OtpCandidate
import dev.shibasis.reaktor.hitl.model.OtpChannel
import dev.shibasis.reaktor.hitl.model.OtpSignalMessage

object OtpMatcher {
    private const val BASE_SCORE = 40
    private const val KEYWORD_BONUS = 35
    private const val SENDER_BONUS = 25
    private const val MAX_SNIPPET = 140
    private val KEYWORDS = listOf(
        "otp",
        "one time",
        "one-time",
        "verification code",
        "passcode",
        "security code",
        "auth code",
        "login code",
        "pin is",
        "code is",
    )
    private val CURRENCY_PREFIX = Regex("""(?i)(?:rs\.?|inr|₹|\$|€|£)\s*$""")
    private val DATE_SEPARATOR = Regex("""^[-/]""")

    fun extract(message: OtpSignalMessage, channel: OtpChannel): OtpCandidate? {
        if (channel.packageAllowList.isNotEmpty() && message.app !in channel.packageAllowList) return null
        val body = combinedText(message)
        if (body.isBlank()) return null
        val senderMatched = matchesSender(message, body, channel.senderPatterns)
        if (channel.senderPatterns.isNotEmpty() && !senderMatched) return null
        val hasKeyword = KEYWORDS.any { body.contains(it, ignoreCase = true) }
        if (!hasKeyword && !senderMatched) return null
        val code = findCode(body, channel.minDigits, channel.maxDigits) ?: return null
        val score = BASE_SCORE + (if (hasKeyword) KEYWORD_BONUS else 0) + (if (senderMatched) SENDER_BONUS else 0)
        return OtpCandidate(
            code = code,
            sender = message.sender.ifBlank { message.title },
            app = message.app,
            snippet = body.take(MAX_SNIPPET),
            receivedAtMillis = message.receivedAtMillis,
            confidence = score.coerceAtMost(100),
        )
    }

    fun matchLatest(
        messages: List<OtpSignalMessage>,
        channel: OtpChannel,
        sinceMillis: Long = 0L,
    ): List<OtpCandidate> = messages
        .filter { it.receivedAtMillis >= sinceMillis }
        .mapNotNull { extract(it, channel) }
        .sortedWith(compareByDescending<OtpCandidate> { it.confidence }.thenByDescending { it.receivedAtMillis })

    private fun combinedText(message: OtpSignalMessage): String =
        (listOf(message.title, message.text) + message.lines)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .joinToString(" · ")

    private fun matchesSender(message: OtpSignalMessage, body: String, patterns: List<String>): Boolean {
        if (patterns.isEmpty()) return false
        val haystack = "${message.sender} ${message.title} $body"
        return patterns.any { pattern -> pattern.isNotBlank() && haystack.contains(pattern, ignoreCase = true) }
    }

    private fun findCode(body: String, minDigits: Int, maxDigits: Int): String? {
        val pattern = Regex("""(?<![A-Za-z0-9])\d{$minDigits,$maxDigits}(?![A-Za-z0-9])""")
        return pattern.findAll(body)
            .firstOrNull { match -> isPlausibleOtp(body, match) }
            ?.value
    }

    private fun isPlausibleOtp(body: String, match: MatchResult): Boolean {
        val before = body.substring(0, match.range.first)
        if (CURRENCY_PREFIX.containsMatchIn(before)) return false
        val after = body.substring(match.range.last + 1)
        if (DATE_SEPARATOR.containsMatchIn(after) && match.value.length == 4) return false
        if (match.value.length == 4 && match.value.startsWith("20") && before.endsWith("-")) return false
        return true
    }
}
