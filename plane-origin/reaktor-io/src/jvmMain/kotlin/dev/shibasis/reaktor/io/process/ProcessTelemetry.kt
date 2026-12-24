package dev.shibasis.reaktor.io.process

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.nio.file.Files
import java.nio.file.Path

/** Point-in-time process memory. A process may disappear between enumeration and reading its RSS. */
data class ResidentProcess(val pid: Long, val residentBytes: Long?)

/** Does not collect command arguments or environment variables, even for authenticated clients. */
object ProcessTelemetry {
    fun descendants(): List<ResidentProcess> = ProcessHandle.current().descendants().use { descendants ->
        descendants.filter(ProcessHandle::isAlive).map { ResidentProcess(it.pid(), residentBytes(it.pid())) }.toList()
    }

    fun residentBytes(pid: Long = ProcessHandle.current().pid()): Long? = runCatching {
        if (System.getProperty("os.name").startsWith("Mac")) darwin(pid) else linux(pid)
    }.getOrNull()

    private fun linux(pid: Long): Long? = Files.newBufferedReader(Path.of("/proc/$pid/status")).useLines { lines ->
        lines.firstOrNull { it.startsWith("VmRSS:") }?.substringAfter(':')?.trim()
            ?.substringBefore(' ')?.toLongOrNull()?.times(1024L)
    }

    private val procPidInfo by lazy {
        val linker = Linker.nativeLinker()
        val function = linker.defaultLookup().find("proc_pidinfo").orElseThrow()
        val signature = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG, ADDRESS, JAVA_INT)
        linker.downcallHandle(function, signature)
    }

    private fun darwin(pid: Long): Long? = Arena.ofConfined().use { arena ->
        val task = arena.allocate(TASK_INFO_SIZE.toLong(), JAVA_LONG.byteAlignment())
        val size = procPidInfo.invokeExact(pid.toInt(), PROC_PIDTASKINFO, 0L, task, TASK_INFO_SIZE) as Int
        if (size == TASK_INFO_SIZE) task.get(JAVA_LONG, JAVA_LONG.byteSize()) else null
    }

    private const val PROC_PIDTASKINFO = 4
    private const val TASK_INFO_SIZE = 96
}
