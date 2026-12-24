package dev.shibasis.reaktor.telemetry.vitals

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cValuesOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFRunLoopAddObserver
import platform.CoreFoundation.CFRunLoopGetMain
import platform.CoreFoundation.CFRunLoopObserverCreateWithHandler
import platform.CoreFoundation.CFRunLoopObserverInvalidate
import platform.CoreFoundation.kCFRunLoopAfterWaiting
import platform.CoreFoundation.kCFRunLoopBeforeTimers
import platform.CoreFoundation.kCFRunLoopBeforeWaiting
import platform.CoreFoundation.kCFRunLoopCommonModes
import platform.Foundation.NSDate
import platform.Foundation.NSProcessInfo
import platform.Foundation.timeIntervalSince1970
import platform.darwin.CTL_KERN
import platform.darwin.KERN_PROC
import platform.darwin.KERN_PROC_PID
import platform.darwin.kinfo_proc
import platform.darwin.sysctl
import platform.posix.getpid
import platform.posix.size_tVar
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@OptIn(ExperimentalForeignApi::class)
actual fun processUptime(): Duration? {
    if (NSProcessInfo.processInfo.environment["ActivePrewarm"] == "1") return null
    return memScoped {
        val info = alloc<kinfo_proc>()
        val size = alloc<size_tVar>().apply { value = sizeOf<kinfo_proc>().convert() }
        if (sysctl(cValuesOf(CTL_KERN, KERN_PROC, KERN_PROC_PID, getpid()), 4u, info.ptr, size.ptr, null, 0u) != 0) return@memScoped null
        val started = info.kp_proc.p_un.__p_starttime
        val nowMicros = (NSDate().timeIntervalSince1970 * 1_000_000).toLong()
        (nowMicros - started.tv_sec * 1_000_000 - started.tv_usec).microseconds.takeIf { it.isPositive() }
    }
}

@OptIn(ExperimentalForeignApi::class)
fun watchMainThreadStalls(threshold: Duration, listener: (Duration) -> Unit): () -> Unit {
    var segmentStart: TimeMark? = null
    val observer = CFRunLoopObserverCreateWithHandler(null, kCFRunLoopAfterWaiting or kCFRunLoopBeforeTimers or kCFRunLoopBeforeWaiting,
        true, Long.MAX_VALUE) { _, activity ->
        segmentStart?.elapsedNow()?.takeIf { it >= threshold }?.let(listener)
        segmentStart = if (activity == kCFRunLoopBeforeWaiting) null else TimeSource.Monotonic.markNow()
    }
    CFRunLoopAddObserver(CFRunLoopGetMain(), observer, kCFRunLoopCommonModes)
    return {
        CFRunLoopObserverInvalidate(observer)
        CFRelease(observer)
    }
}

object DarwinVitals {
    private var stop: (() -> Unit)? = null

    fun attach() {
        if (stop == null) stop = watchMainThreadStalls(AppPerformance.LongFrame) { AppPerformance.longFrame(it) }
    }
}
