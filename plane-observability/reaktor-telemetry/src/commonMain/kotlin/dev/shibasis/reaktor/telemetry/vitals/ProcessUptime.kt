package dev.shibasis.reaktor.telemetry.vitals

import kotlin.time.Duration

expect fun processUptime(): Duration?
