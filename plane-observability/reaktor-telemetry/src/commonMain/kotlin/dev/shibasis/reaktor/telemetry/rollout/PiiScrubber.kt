package dev.shibasis.reaktor.telemetry.rollout

/**
 * Redacts personally identifiable information and credential material before telemetry packets
 * leave the rollout evaluator.
 */
object PiiScrubber {
    private val privateKeyBlockRegex = Regex(
        """-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----""",
    )
    private val privateKeyHeaderRegex = Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----""")
    private val jwtRegex = Regex("""eyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}""")
    private val bearerRegex = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val basicAuthRegex = Regex("""(?i)\bBasic\s+[A-Za-z0-9+/=]{12,}""")
    private val awsKeyRegex = Regex("""\b(?:AKIA|ASIA)[0-9A-Z]{16}\b""")
    private val tokenPrefixRegex = Regex(
        """\b(?:rkt|rkr|sk|pk|ghp|gho|ghu|ghs|glc|xoxb|xoxp|github_pat)_[A-Za-z0-9_-]{8,}\b""",
    )
    private val emailRegex = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val ipv4Regex = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val phoneRegex = Regex("""(?<!\w)(?:\+?\d{1,3}[\s.-]?)?\(?\d{3}\)?[\s.-]\d{3}[\s.-]\d{4}(?!\w)""")
    private val ssnRegex = Regex("""\b\d{3}-\d{2}-\d{4}\b""")
    private val secretAssignmentRegex = Regex(
        """(?i)\b(password|passwd|secret|token|api[_-]?key|authorization|cookie|private[_-]?key)""" +
            """\s*[:=]\s*(?!\[REDACTED\])\S+""",
    )

    private const val REDACTED = "[REDACTED]"

    private val credentialPatterns = listOf(
        privateKeyBlockRegex,
        privateKeyHeaderRegex,
        jwtRegex,
        bearerRegex,
        basicAuthRegex,
        awsKeyRegex,
        tokenPrefixRegex,
    )

    private val identityPatterns = listOf(
        emailRegex,
        ssnRegex,
        phoneRegex,
        ipv4Regex,
    )

    fun scrub(text: String): String {
        var cleaned = text
        for (pattern in credentialPatterns) {
            cleaned = pattern.replace(cleaned, REDACTED)
        }
        cleaned = secretAssignmentRegex.replace(cleaned) { match -> "${match.groupValues[1]}=$REDACTED" }
        for (pattern in identityPatterns) {
            cleaned = pattern.replace(cleaned, REDACTED)
        }
        return cleaned
    }

    fun containsPii(text: String): Boolean =
        credentialPatterns.any { it.containsMatchIn(text) } ||
            secretAssignmentRegex.containsMatchIn(text) ||
            identityPatterns.any { it.containsMatchIn(text) }
}
