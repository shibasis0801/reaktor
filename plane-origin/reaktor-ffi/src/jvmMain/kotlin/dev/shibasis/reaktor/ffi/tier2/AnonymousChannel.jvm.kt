package dev.shibasis.reaktor.ffi.tier2

import dev.shibasis.reaktor.ffi.tier1.PanamaDowncalls
import dev.shibasis.reaktor.ffi.tier1.PanamaFfiRuntime
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** Send the borrowed fd via SCM_RIGHTS and the region identity via an authenticated control channel. */
fun <T> PanamaFfiRuntime.withAnonymousShm(
    entries: Int = 256,
    bytes: Int = 4 * 1024 * 1024,
    body: (fd: Int, region: ShmRingRegion) -> T,
): T = withShm { calls ->
    Arena.ofConfined().use { local ->
        val fd = local.allocate(ValueLayout.JAVA_INT)
        val label = local.allocateFrom("rffi")
        val channel = calls.shmAnonymous.invokeExact(label, entries, bytes, fd) as MemorySegment
        useChannel(calls, channel, local) { body(fd.get(ValueLayout.JAVA_INT, 0L), it) }
    }
}

/** Attaches a duplicate. Ownership of the original descriptor stays with the caller. */
fun <T> PanamaFfiRuntime.withAttachedShm(
    fd: Int,
    expectedIdentity: ByteArray,
    body: (ShmRingRegion) -> T,
): T = withShm { calls ->
    require(fd >= 0 && expectedIdentity.size == 16)
    Arena.ofConfined().use { local ->
        val key = local.allocate(16L).copyFrom(MemorySegment.ofArray(expectedIdentity))
        val channel = calls.shmAttach.invokeExact(fd, key) as MemorySegment
        useChannel(calls, channel, local, body)
    }
}

private fun <T> PanamaFfiRuntime.useChannel(
    calls: PanamaDowncalls,
    channel: MemorySegment,
    local: Arena,
    body: (ShmRingRegion) -> T,
): T {
    check(channel != MemorySegment.NULL) { "SHM channel unavailable or identity mismatch" }
    try {
        val size = local.allocate(ValueLayout.JAVA_LONG)
        val address = calls.shmBase.invokeExact(channel, size) as MemorySegment
        return ShmRingRegion.borrowed(address, size.get(ValueLayout.JAVA_LONG, 0L)).use { region ->
            region.nativeDoorbellWake = this::wakeShmDoorbell
            region.nativeDoorbellWait = this::waitShmDoorbell
            body(region)
        }
    } finally {
        calls.shmClose.invokeExact(channel, 0)
    }
}
