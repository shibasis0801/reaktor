package dev.shibasis.reaktor.telemetry.vitals

import java.lang.management.ManagementFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

actual fun processUptime(): Duration? = ManagementFactory.getRuntimeMXBean().uptime.milliseconds
