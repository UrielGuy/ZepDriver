package com.zepdriver.pinet.core

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * [SshConnector] on JSch (the com.github.mwiede fork).
 *
 * Nothing is logged: JSch's default logger is a no-op and this class adds none.
 *
 * @param keepAliveIntervalMs how often an idle session pings the server.
 *   Three unanswered pings mark the session dead.
 */
class JschSshConnector(private val keepAliveIntervalMs: Int = 10_000) : SshConnector {

    override fun connect(
        target: SshTarget,
        verifier: HostKeyVerifier,
        socketFactory: SocketFactory?,
        timeoutMs: Int,
    ): Shell {
        val jsch = JSch()
        val hostKeys = VerifyingHostKeys(target.host, verifier)
        jsch.hostKeyRepository = hostKeys
        val session = try {
            jsch.getSession(target.username, target.host, target.port)
        } catch (e: JSchException) {
            throw IOException(e.message ?: "Bad SSH target", e)
        }
        session.setPassword(target.password)
        session.userInfo = PasswordAnswers(target.password)
        // "yes" makes JSch refuse whatever the repository does not vouch for,
        // without trying to prompt or to write a known_hosts file.
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("PreferredAuthentications", "password,keyboard-interactive")
        // The key exchange and host key lists stay JSch's defaults: it drops
        // what the runtime cannot do. On Android that removes curve25519 and
        // ssh-ed25519 (they need Java 11/15 APIs or BouncyCastle) and leaves
        // ecdh-sha2-nistp* with ECDSA or RSA host keys, which every stock
        // OpenSSH still offers. Ciphers: AES-CTR first, because it behaves the
        // same on every provider, whereas AES-GCM leans on provider details.
        session.setConfig("cipher.c2s", CIPHERS)
        session.setConfig("cipher.s2c", CIPHERS)
        session.setSocketFactory(TimedSocketFactory(socketFactory ?: SocketFactory.getDefault(), timeoutMs))
        session.setDaemonThread(true)
        try {
            session.setServerAliveInterval(keepAliveIntervalMs)
            session.setServerAliveCountMax(3)
            session.connect(timeoutMs)
        } catch (e: JSchException) {
            session.disconnect()
            hostKeys.rejected?.let { throw HostKeyRejectedException(it) }
            val message = e.message.orEmpty()
            if (AUTH_FAILURES.any { message.contains(it, ignoreCase = true) }) {
                throw AuthFailedException("Wrong user name or password for ${target.username}@${target.host}")
            }
            throw IOException("SSH connection to ${target.host} failed: $message", e)
        }
        return JschShell(session, target.username, target.password)
    }

    private companion object {
        const val CIPHERS = "aes128-ctr,aes256-ctr,aes192-ctr,aes128-gcm@openssh.com,aes256-gcm@openssh.com"
        val AUTH_FAILURES = listOf("Auth fail", "Auth cancel", "MaxAuthTries", "Too many authentication failures")
    }
}

/** OpenSSH-style fingerprint of a public key blob: `SHA256:` plus unpadded base64. */
internal fun sha256Fingerprint(keyBlob: ByteArray): String =
    "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(keyBlob))

/** The algorithm name an SSH public key blob starts with, such as `ssh-ed25519`. */
internal fun keyBlobType(keyBlob: ByteArray): String {
    if (keyBlob.size < 4) return "unknown"
    val length = ((keyBlob[0].toInt() and 0xff) shl 24) or ((keyBlob[1].toInt() and 0xff) shl 16) or
        ((keyBlob[2].toInt() and 0xff) shl 8) or (keyBlob[3].toInt() and 0xff)
    if (length <= 0 || length > keyBlob.size - 4) return "unknown"
    return String(keyBlob, 4, length, Charsets.US_ASCII)
}

/** Stands in for known_hosts: holds nothing and asks the [verifier] about every key. */
private class VerifyingHostKeys(private val host: String, private val verifier: HostKeyVerifier) : HostKeyRepository {
    @Volatile
    var rejected: HostKey? = null

    override fun check(host: String?, key: ByteArray): Int {
        val presented = HostKey(this.host, keyBlobType(key), sha256Fingerprint(key))
        if (verifier.accept(presented)) return HostKeyRepository.OK
        rejected = presented
        return HostKeyRepository.NOT_INCLUDED
    }

    override fun add(hostkey: com.jcraft.jsch.HostKey?, ui: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID(): String = "pinet"
    override fun getHostKey(): Array<com.jcraft.jsch.HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<com.jcraft.jsch.HostKey> = emptyArray()
}

/**
 * Answers keyboard-interactive prompts with the login password, once. A second
 * round means the server did not like it (or wants something we do not have,
 * such as a one-time code), so that round is cancelled instead of looping.
 */
private class PasswordAnswers(private val password: String) : UserInfo, UIKeyboardInteractive {
    private var answered = false

    override fun promptKeyboardInteractive(
        destination: String?,
        name: String?,
        instruction: String?,
        prompt: Array<String>,
        echo: BooleanArray?,
    ): Array<String>? {
        if (prompt.isEmpty()) return emptyArray()
        if (answered) return null
        answered = true
        return Array(prompt.size) { password }
    }

    override fun getPassphrase(): String? = null
    override fun getPassword(): String? = null
    override fun promptPassword(message: String?): Boolean = false
    override fun promptPassphrase(message: String?): Boolean = false
    override fun promptYesNo(message: String?): Boolean = false
    override fun showMessage(message: String?) = Unit
}

/** JSch ignores its connect timeout when given a socket factory, so the timeout is applied here. */
private class TimedSocketFactory(
    private val factory: SocketFactory,
    private val timeoutMs: Int,
) : com.jcraft.jsch.SocketFactory {
    override fun createSocket(host: String, port: Int): Socket {
        val socket = factory.createSocket()
        try {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
        } catch (e: IOException) {
            runCatching { socket.close() }
            throw e
        }
        return socket
    }

    override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
    override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
}

internal class JschShell(
    private val session: Session,
    private val username: String,
    private val password: String,
) : Shell {
    private val lock = ReentrantLock()

    /** Whether the login user is root; null until the first sudo command asks. */
    private var root: Boolean? = if (username == "root") true else null

    // Random, so no command output can be mistaken for sudo's prompt or for
    // the line that says the command proper has started.
    private val promptMark: String
    private val startMark: String

    init {
        val id = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        promptMark = "pinet-sudo-prompt-$id:"
        startMark = "pinet-sudo-started-$id:"
    }

    override val isConnected: Boolean get() = session.isConnected

    // Not under the lock, so closing also aborts a command that is running.
    override fun close() = session.disconnect()

    override fun exec(command: String, sudo: Boolean, stdin: String?, timeoutMs: Long): ExecResult {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        try {
            // Waiting for another caller's command counts against this one's time.
            if (!lock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) throw timedOut(timeoutMs)
        } catch (e: InterruptedException) {
            throw interrupted()
        }
        try {
            val input = stdin?.toByteArray(Charsets.UTF_8)
            if (sudo && !isRoot(deadline, timeoutMs)) return execSudo(command, input, deadline, timeoutMs)
            return run(plainCommandLine(command), input, null, deadline, timeoutMs)
        } finally {
            lock.unlock()
        }
    }

    private fun isRoot(deadline: Long, timeoutMs: Long): Boolean {
        root?.let { return it }
        val uid = run(plainCommandLine("id -u"), null, null, deadline, timeoutMs)
        return (uid.stdout.trim() == "0").also { if (uid.ok) root = it }
    }

    private fun execSudo(command: String, stdin: ByteArray?, deadline: Long, timeoutMs: Long): ExecResult {
        val gate = SudoGate(promptMark, startMark)
        val result = run(sudoCommandLine(command, promptMark, startMark), stdin, gate, deadline, timeoutMs)
        if (gate.started) return result
        // The command never ran: whatever is on stderr is sudo (or the shell
        // failing to find sudo) explaining why.
        val said = gate.preamble().replace(promptMark, "").trim()
        val failed = ExecResult(result.exitCode, result.stdout, said)
        throw PiCommandException(sudoFailureMessage(username, said, gate.passwordRefused, result.exitCode), failed)
    }

    /**
     * Runs one exec channel to the end. With a [gate] the command line is a
     * sudo one: stdin is held back until sudo has either started the command
     * or asked for the password, so the password can never end up as the
     * command's input and the caller's stdin can never be eaten as a password.
     */
    private fun run(commandLine: String, stdin: ByteArray?, gate: SudoGate?, deadline: Long, timeoutMs: Long): ExecResult {
        val channel = try {
            session.openChannel("exec") as ChannelExec
        } catch (e: JSchException) {
            throw lost(e)
        }
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        gate?.commandStderr = stderr
        var feeder: Thread? = null
        try {
            channel.setCommand(commandLine.toByteArray(Charsets.UTF_8))
            channel.setInputStream(null)
            // JSch's reader thread writes into these, in order, before it
            // marks the channel closed; so once isClosed is true they are complete.
            channel.setOutputStream(stdout)
            channel.setErrStream(gate ?: stderr)
            val remoteStdin = channel.getOutputStream()
            try {
                channel.connect(remainingMs(deadline).coerceAtLeast(1).toInt())
            } catch (e: JSchException) {
                if (!session.isConnected) throw lost(e)
                if (remainingMs(deadline) <= 0) throw timedOut(timeoutMs)
                throw IOException("Could not start the command: ${e.message}", e)
            }
            // Fed from its own thread: a command that does not read its input
            // blocks the write, and the timeout below must still fire.
            feeder = thread(isDaemon = true, name = "pinet-ssh-stdin") {
                try {
                    remoteStdin.use { feed(it, stdin, gate) }
                } catch (_: IOException) {
                    // The channel went away; the loop below reports why.
                } catch (_: InterruptedException) {
                }
            }
            while (!channel.isClosed) {
                if (gate?.passwordRefused == true) break
                if (!session.isConnected) throw lost(null)
                if (remainingMs(deadline) <= 0) {
                    // Best effort: sshd only delivers signals to processes it may signal.
                    runCatching { channel.sendSignal("TERM") }
                    throw timedOut(timeoutMs)
                }
                try {
                    Thread.sleep(POLL_MS)
                } catch (e: InterruptedException) {
                    throw interrupted()
                }
            }
            val exitCode = channel.exitStatus
            // A dying session closes its channels too; tell that from a real exit.
            if (exitCode == -1 && !session.isConnected) throw lost(null)
            return ExecResult(exitCode, stdout.toString(Charsets.UTF_8), stderr.toString(Charsets.UTF_8))
        } finally {
            gate?.finish()
            channel.disconnect()
            feeder?.interrupt()
        }
    }

    private fun feed(remoteStdin: OutputStream, stdin: ByteArray?, gate: SudoGate?) {
        if (gate != null) {
            var prompts = 0
            while (true) {
                when (gate.await(prompts)) {
                    SudoGate.Event.STARTED -> break
                    SudoGate.Event.FINISHED -> return
                    SudoGate.Event.PROMPT -> {
                        if (prompts > 0) {
                            // Asked again: the password was wrong. Stop here
                            // rather than burn sudo's remaining attempts.
                            gate.passwordRefused = true
                            return
                        }
                        prompts = 1
                        remoteStdin.write((password + "\n").toByteArray(Charsets.UTF_8))
                        remoteStdin.flush()
                    }
                }
            }
        }
        if (stdin != null) {
            remoteStdin.write(stdin)
            remoteStdin.flush()
        }
    }

    private fun remainingMs(deadline: Long): Long = (deadline - System.nanoTime()) / 1_000_000

    // The command is left out of these messages: it may carry a Wi-Fi passphrase.
    private fun timedOut(timeoutMs: Long) = IOException("The command did not finish within $timeoutMs ms")

    private fun lost(cause: Exception?) = IOException("The SSH connection was lost", cause)

    private fun interrupted(): IOException {
        Thread.currentThread().interrupt()
        return InterruptedIOException("Interrupted while running a command")
    }

    private companion object {
        const val POLL_MS = 10L
    }
}

// The login shell could be anything; sh -c makes the syntax predictable.
internal fun plainCommandLine(command: String): String = "sh -c ${shQuote(command)}"

/**
 * The sudo invocation for [command]. `-S -p` makes sudo ask on stderr with
 * [promptMark] and read the password from stdin, so the password is never on
 * a command line. The inner shell prints [startMark] on stderr before the
 * command: everything before it is sudo's own chatter (lecture, prompts,
 * warnings), everything after it is the command's.
 */
internal fun sudoCommandLine(command: String, promptMark: String, startMark: String): String =
    "sudo -S -p ${shQuote(promptMark)} -- sh -c " +
        shQuote("printf %s \"\$1\" >&2; exec sh -c \"\$2\"") +
        " sh ${shQuote(startMark)} ${shQuote(command)}"

internal fun sudoFailureMessage(username: String, sudoSaid: String, passwordRefused: Boolean, exitCode: Int): String {
    val text = sudoSaid.lowercase()
    return when {
        passwordRefused || "incorrect password" in text || "try again" in text ->
            "sudo on the Pi did not accept the password of $username."
        "not in the sudoers" in text || "not allowed to" in text || "may not run sudo" in text ->
            "The user $username is not allowed to use sudo on the Pi."
        exitCode == 127 || "sudo: not found" in text || "sudo: command not found" in text ->
            "sudo is not installed on the Pi. Log in as root, or install sudo."
        sudoSaid.isEmpty() -> "sudo failed on the Pi (exit code $exitCode)."
        else -> "sudo failed on the Pi: ${sudoSaid.lines().last { it.isNotBlank() }.trim()}"
    }
}

/**
 * Sits on the stderr of a sudo command. Holds back everything up to the start
 * marker, reports password prompts and the start to the stdin feeder, and
 * passes the command's own stderr through to [commandStderr].
 */
internal class SudoGate(promptMark: String, startMark: String) : OutputStream() {
    enum class Event { PROMPT, STARTED, FINISHED }

    private val promptMark = promptMark.toByteArray(Charsets.UTF_8)
    private val startMark = startMark.toByteArray(Charsets.UTF_8)
    private val monitor = Object()
    private val held = ByteArrayOutputStream()
    private var scanned = 0
    private var prompts = 0
    private var finished = false

    var commandStderr: OutputStream = ByteArrayOutputStream()

    @Volatile
    var started = false
        private set

    @Volatile
    var passwordRefused = false

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (started) {
            commandStderr.write(b, off, len)
            return
        }
        synchronized(monitor) {
            held.write(b, off, len)
            val bytes = held.toByteArray()
            val start = indexOf(bytes, startMark, 0)
            if (start >= 0) {
                val after = start + startMark.size
                commandStderr.write(bytes, after, bytes.size - after)
                held.reset()
                held.write(bytes, 0, start)
                started = true
            } else {
                while (true) {
                    val prompt = indexOf(bytes, promptMark, scanned)
                    if (prompt < 0) break
                    prompts++
                    scanned = prompt + promptMark.size
                }
            }
            monitor.notifyAll()
        }
    }

    /** Blocks until sudo has prompted more than [seenPrompts] times, the command started, or the channel ended. */
    fun await(seenPrompts: Int): Event = synchronized(monitor) {
        while (!started && prompts <= seenPrompts && !finished) monitor.wait()
        when {
            started -> Event.STARTED
            prompts > seenPrompts -> Event.PROMPT
            else -> Event.FINISHED
        }
    }

    fun finish() = synchronized(monitor) {
        finished = true
        monitor.notifyAll()
    }

    /** What sudo itself wrote before the command started (or instead of starting it). */
    fun preamble(): String = synchronized(monitor) { held.toString(Charsets.UTF_8) }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        outer@ for (i in from..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
