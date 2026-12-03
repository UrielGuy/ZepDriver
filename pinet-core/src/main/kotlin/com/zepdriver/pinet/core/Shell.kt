package com.zepdriver.pinet.core

import java.io.Closeable
import java.io.IOException

/** What one remote command produced. */
data class ExecResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val ok: Boolean get() = exitCode == 0
}

/**
 * A command channel to the Pi. All calls block; callers keep them off the
 * main thread. Implementations are safe to call from several threads, and
 * run one command at a time.
 */
interface Shell : Closeable {
    /**
     * Runs [command] with `sh -c` on the Pi and waits for it to end.
     *
     * @param sudo run as root. The implementation supplies the login password
     *   to sudo when sudo asks for one.
     * @param stdin text fed to the command's standard input.
     * @throws IOException when the connection is lost or [timeoutMs] passes.
     *   A command that merely exits non-zero is returned, not thrown.
     */
    @Throws(IOException::class)
    fun exec(command: String, sudo: Boolean = false, stdin: String? = null, timeoutMs: Long = 30_000): ExecResult

    /** False once the connection is known to be gone. */
    val isConnected: Boolean
}

/** A command the Pi ran but refused, with a message fit to show the user. */
class PiCommandException(message: String, val result: ExecResult? = null) : IOException(message)

/** Quotes [s] as one POSIX shell word. */
fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
