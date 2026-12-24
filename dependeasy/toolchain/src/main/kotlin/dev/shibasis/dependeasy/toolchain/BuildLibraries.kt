package dev.shibasis.dependeasy.toolchain

object BuildLibraries {
    const val GradleToolingRepository = "https://repo.gradle.org/gradle/libs-releases"
    const val Serialization = "1.13.0"
    const val Coroutines = "1.11.0"
    const val Brotli = "1.24.0"
    const val SnakeYaml = "2.7"
    const val CommonsCompress = "org.apache.commons:commons-compress:1.28.0"
    const val Xz = "org.tukaani:xz:1.12"
    const val Postgres = "org.postgresql:postgresql:42.7.15"
    // alpha.7 crashes on a trailing blank line in the KtLint wrapper. Keep the baseline-producing version.
    const val Detekt = "2.0.0-alpha.6"
}
