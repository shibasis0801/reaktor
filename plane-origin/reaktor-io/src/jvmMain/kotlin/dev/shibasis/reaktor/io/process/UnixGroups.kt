package dev.shibasis.reaktor.io.process

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout.JAVA_INT
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/** The JVM owns the pipes. An independent guardian remains outside the group it may need to reap. */
internal class UnixGroup private constructor(val guardian: Process, val pid: Long) {
    // Capture the identity at launch. Looking it up later could return a different process after PID reuse.
    val handle = ProcessHandle.of(pid)

    fun stop(grace: Duration) {
        if (!guardian.isAlive) return
        var interrupted = Thread.interrupted()
        try {
            signal(TERM)
            if (!interrupted && guardian.waitFor(grace.inWholeMilliseconds, TimeUnit.MILLISECONDS)) return
        } catch (_: InterruptedException) {
            interrupted = true
        } finally {
            if (guardian.isAlive) {
                signal(KILL)
                try {
                    guardian.waitFor(2, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun signal(number: Int) {
        if (guardian.isAlive && pid > 1 && handle.orElse(null)?.isAlive == true) {
            posix("kill", -pid.toInt(), number)
        }
    }

    companion object {
        private const val TERM = 15
        private const val KILL = 9
        private val os = System.getProperty("os.name")
        val supported = os.startsWith("Mac") || os == "Linux"

        private val python by lazy {
            listOf("/usr/bin/python3", "/usr/local/bin/python3").firstOrNull { Files.isExecutable(Path.of(it)) }
                ?: throw IOException("Process group supervision requires Python 3")
        }

        private var hostWatch: Process? = null

        /** Called only in a dedicated host JVM, before it starts accepting work. */
        @Synchronized
        fun superviseHost() {
            if (!supported || hostWatch?.isAlive == true) return
            val owner = ProcessHandle.current().pid()
            if (posix("getpgid", 0) != owner.toInt()) {
                check(posix("setpgid", 0, 0) == 0) { "Could not isolate the host process group" }
            }
            val group = launch(ProcessBuilder(), discardOutput = true)
            check(group.pid == owner)
            group.guardian.outputStream.close()
            group.guardian.inputStream.close()
            group.guardian.errorStream.close()
            hostWatch = group.guardian
        }

        fun launch(builder: ProcessBuilder, discardOutput: Boolean): UnixGroup {
            val owner = ProcessHandle.current().pid()
            val host = builder.command().isEmpty()
            val mode = if (host) "host" else if (discardOutput) "discard" else "pipe"
            val env = builder.environment()
            val command = builder.command().toList()
            val frame = if (host) byteArrayOf() else encode(command, env)
            env.clear()
            builder.command(python, "-I", "-S", "-B", "-c", Guardian, owner.toString(), mode)
            val process = builder.start()
            try {
                if (!host) DataOutputStream(process.outputStream).apply {
                    writeInt(frame.size)
                    write(frame)
                    flush()
                }
                val pid = try {
                    DataInputStream(process.inputStream).readLong()
                } catch (end: EOFException) {
                    throw IOException("Process guardian exited before confirming the process group", end)
                }
                if (pid !in 1..Int.MAX_VALUE.toLong()) throw IOException("Could not launch ${command.firstOrNull()}")
                return UnixGroup(process, pid)
            } catch (error: Throwable) {
                process.destroy()
                throw error
            }
        }

        private fun encode(command: List<String>, env: Map<String, String>): ByteArray {
            require(command.none { '\u0000' in it }) { "Invalid NUL in command" }
            val fields = listOf(command.size.toString()) + command + env.map { "${it.key}=${it.value}" }
            return fields.joinToString("\u0000").encodeToByteArray()
        }

        private fun posix(name: String, vararg arguments: Int): Int {
            val linker = Linker.nativeLinker()
            val function = linker.defaultLookup().find(name).orElseThrow()
            val signature = FunctionDescriptor.of(JAVA_INT, *Array(arguments.size) { JAVA_INT })
            return linker.downcallHandle(function, signature).invokeWithArguments(arguments.toList()) as Int
        }
    }
}

/**
 * Only the fixed program is passed to the isolated interpreter. The length-delimited frame preserves
 * the exact environment and leaves stdin positioned at the first byte of the caller's protocol.
 * The parent watch is armed before fork. The group leader stays unreaped until the group is signalled.
 */
private val Guardian = """
    import os, sys, select, signal, struct
    owner, mode = int(sys.argv[1]), sys.argv[2]
    os.setpgid(0, 0)
    wake, notify = os.pipe()
    os.set_blocking(notify, False)
    signal.set_wakeup_fd(notify)
    for sig in (signal.SIGTERM, signal.SIGUSR1):
        signal.signal(sig, lambda *_: None)

    if sys.platform == "darwin":
        queue = select.kqueue()
        queue.control([
            select.kevent(owner, filter=select.KQ_FILTER_PROC, flags=select.KQ_EV_ADD, fflags=select.KQ_NOTE_EXIT),
            select.kevent(wake, filter=select.KQ_FILTER_READ, flags=select.KQ_EV_ADD)
        ], 0, 0)
        def watch_child(pid):
            event = select.kevent(pid, filter=select.KQ_FILTER_PROC, flags=select.KQ_EV_ADD, fflags=select.KQ_NOTE_EXIT)
            queue.control([event], 0, 0)
        def events():
            for event in queue.control([], 2):
                if event.filter == select.KQ_FILTER_PROC:
                    return b"" if event.ident == owner else bytes([signal.SIGCHLD])
            return os.read(wake, 4096)
    else:
        import ctypes, errno
        signal.signal(signal.SIGCHLD, lambda *_: None)
        libc = ctypes.CDLL(None)
        PR_SET_PDEATHSIG, PR_SET_CHILD_SUBREAPER = 1, 36
        if libc.prctl(PR_SET_PDEATHSIG, signal.SIGUSR1, 0, 0, 0) != 0:
            raise OSError("cannot arm parent death signal")
        if libc.prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) != 0:
            raise OSError("cannot reap descendants")
        watches = [wake]
        if hasattr(os, "pidfd_open"):
            try:
                watches.append(os.pidfd_open(owner))
            except OSError as error:
                # Older kernels and restricted containers can still deliver PR_SET_PDEATHSIG.
                if error.errno not in (errno.ENOSYS, errno.EPERM, errno.EINVAL):
                    raise
        def events():
            ready = select.select(watches, [], [])[0]
            if wake not in ready:
                return b""
            return os.read(wake, 4096)

    def leader_exited(signals):
        if signal.SIGCHLD not in signals:
            return False
        if sys.platform == "darwin":
            return True  # The kqueue watch reports only NOTE_EXIT on the leader.
        # A stop/continue or an adopted orphan's exit is not the leader's exit.
        return os.waitid(os.P_PID, group, os.WEXITED | os.WNOWAIT | os.WNOHANG) is not None

    def read_exact(length):
        data = bytearray()
        while len(data) < length:
            chunk = os.read(0, length - len(data))
            if not chunk:
                raise EOFError()
            data.extend(chunk)
        return bytes(data)

    def spawn():
        import shutil
        fields = read_exact(struct.unpack(">I", read_exact(4))[0]).split(b"\0")
        offset = int(fields[0]) + 1
        argv = fields[1:offset]
        env = dict(pair.split(b"=", 1) for pair in fields[offset:])
        if not shutil.which(argv[0], path=env.get(b"PATH", os.defpath.encode())):
            os.write(1, struct.pack(">q", -1))
            sys.exit(127)
        # Hold the child until the group and exit watch exist, even for an immediate exit.
        gate, release = os.pipe()
        pid = os.fork()
        if pid:
            os.close(gate)
            os.setpgid(pid, pid)
            if sys.platform == "darwin":
                watch_child(pid)
            os.write(release, b"1")
            os.close(release)
            return pid
        try:
            os.close(release)
            if not os.read(gate, 1):
                os._exit(127)
            signal.set_wakeup_fd(-1)
            for sig in (signal.SIGTERM, signal.SIGCHLD, signal.SIGUSR1, signal.SIGPIPE):
                signal.signal(sig, signal.SIG_DFL)
            os.write(1, struct.pack(">q", os.getpid()))
            if mode == "discard":
                os.dup2(os.open(os.devnull, os.O_WRONLY), 1)
            os.execvpe(argv[0], argv, env)
        finally:
            os._exit(127)

    if os.getppid() != owner:
        sys.exit(1)
    if mode == "host":
        if os.getpgid(owner) != owner:
            sys.exit(1)
        group = owner
        os.write(1, struct.pack(">q", owner))
    else:
        group = spawn()
    for fd in (0, 1, 2):
        os.close(fd)
    owner_exited = False
    try:
        while os.getppid() == owner:
            signals = events()
            if not signals:
                owner_exited = True
                break
            if mode != "host" and (signal.SIGTERM in signals or leader_exited(signals)):
                break
    finally:
        if group > 1 and (mode != "host" or owner_exited or os.getppid() != owner):
            try:
                os.killpg(group, signal.SIGKILL)
            except (ProcessLookupError, PermissionError):
                # Darwin returns EPERM when the group contains only an exited leader.
                pass
    if mode != "host":
        _, status = os.waitpid(group, 0)
        if sys.platform == "linux":
            try:
                while True:
                    os.waitpid(-group, 0)
            except ChildProcessError:
                pass
        os._exit(os.WEXITSTATUS(status) if os.WIFEXITED(status) else 128 + os.WTERMSIG(status))
""".trimIndent()
