package com.zepdriver.pinet.core

import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.digest.BuiltinDigests
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.UserAuthFactory
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.concurrent.thread

/**
 * An SSH server on 127.0.0.1 that really runs commands with `sh -c`, with a
 * fake `sudo` and `id` first on PATH so the sudo paths can be exercised
 * without being (or not being) root on the build machine.
 */
class TestSshServer(dir: Path, authFactories: List<UserAuthFactory>? = null) : AutoCloseable {
    /** How the fake sudo behaves: `nopasswd`, `password`, `notsudoer` or `missing`. */
    @Volatile var sudoMode = "nopasswd"

    /** What the fake `id -u` prints. */
    @Volatile var uid = 1000

    /** Every argument list the fake sudo was started with. */
    val sudoLog: Path = dir.resolve("sudo.log")

    private val bin = Files.createDirectories(dir.resolve("bin"))
    private val sshd = SshServer.setUpDefaultServer()

    val port: Int get() = sshd.port
    val fingerprint: String
    val keyType: String

    init {
        script("sudo", FAKE_SUDO)
        script("id", FAKE_ID)
        sshd.host = "127.0.0.1"
        sshd.port = 0
        sshd.keyPairProvider = SimpleGeneratorHostKeyProvider()
        sshd.setPasswordAuthenticator { user, password, _ -> user == USER && password == PASSWORD }
        if (authFactories != null) sshd.userAuthFactories = authFactories
        sshd.setCommandFactory { _, command -> ShCommand(command) }
        sshd.start()
        val key = sshd.keyPairProvider.loadKeys(null).first().public
        fingerprint = KeyUtils.getFingerPrint(BuiltinDigests.sha256, key)
        keyType = KeyUtils.getKeyType(key)
    }

    fun target(password: String = PASSWORD) = SshTarget("127.0.0.1", port, USER, password)

    /** Drops every connection at once, like a pulled cable (but with a TCP reset). */
    override fun close() = sshd.stop(true)

    private fun script(name: String, body: String) {
        val file = bin.resolve(name)
        Files.writeString(file, body)
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    private inner class ShCommand(private val command: String) : Command {
        private lateinit var stdin: InputStream
        private lateinit var stdout: OutputStream
        private lateinit var stderr: OutputStream
        private lateinit var exit: ExitCallback
        private var process: Process? = null

        override fun setInputStream(input: InputStream) { stdin = input }
        override fun setOutputStream(out: OutputStream) { stdout = out }
        override fun setErrorStream(err: OutputStream) { stderr = err }
        override fun setExitCallback(callback: ExitCallback) { exit = callback }

        override fun start(channel: ChannelSession, env: Environment) {
            val builder = ProcessBuilder("sh", "-c", command)
            builder.environment().apply {
                put("PATH", "$bin:/usr/bin:/bin")
                put("FAKE_SUDO_MODE", sudoMode)
                put("FAKE_SUDO_PASSWORD", SUDO_PASSWORD)
                put("FAKE_SUDO_LOG", sudoLog.toString())
                put("FAKE_UID", uid.toString())
            }
            val p = builder.start().also { process = it }
            thread(isDaemon = true) {
                runCatching {
                    p.outputStream.use { sink ->
                        val buffer = ByteArray(4096)
                        while (true) {
                            val n = stdin.read(buffer)
                            if (n < 0) break
                            sink.write(buffer, 0, n)
                            sink.flush()
                        }
                    }
                }
            }
            val out = thread(isDaemon = true) { runCatching { p.inputStream.copyTo(stdout); stdout.flush() } }
            val err = thread(isDaemon = true) { runCatching { pump(p.errorStream, stderr) } }
            thread(isDaemon = true) {
                val code = p.waitFor()
                out.join()
                err.join()
                exit.onExit(code)
            }
        }

        // Unbuffered, so a sudo prompt reaches the client while sudo waits for the answer.
        private fun pump(from: InputStream, to: OutputStream) {
            val buffer = ByteArray(4096)
            while (true) {
                val n = from.read(buffer)
                if (n < 0) break
                to.write(buffer, 0, n)
                to.flush()
            }
        }

        override fun destroy(channel: ChannelSession) {
            process?.descendants()?.forEach { it.destroyForcibly() }
            process?.destroyForcibly()
        }
    }

    companion object {
        const val USER = "pi"
        const val PASSWORD = "raspberry pi's \"pw\" \$1"

        /** The password the fake sudo wants in `password` mode. */
        @Volatile var SUDO_PASSWORD = PASSWORD

        private val FAKE_ID = """
            #!/bin/sh
            if [ "${'$'}1" = -u ]; then echo "${'$'}FAKE_UID"; else exec /usr/bin/id "${'$'}@"; fi
        """.trimIndent() + "\n"

        // Follows sudo closely where it matters: the prompt goes to stderr,
        // the password is read from stdin one byte at a time (so the rest of
        // stdin is left for the command), three attempts.
        private val FAKE_SUDO = """
            #!/bin/sh
            printf '%s\n' "${'$'}*" >> "${'$'}FAKE_SUDO_LOG"
            prompt='[sudo] password: '
            while [ ${'$'}# -gt 0 ]; do
              case "${'$'}1" in
                -S|-n|-k) shift ;;
                -p) prompt=${'$'}2; shift 2 ;;
                --) shift; break ;;
                *) break ;;
              esac
            done
            case "${'$'}FAKE_SUDO_MODE" in
              missing) echo "sh: 1: sudo: not found" >&2; exit 127 ;;
              notsudoer)
                printf %s "${'$'}prompt" >&2
                IFS= read -r pw
                echo "pi is not in the sudoers file." >&2
                exit 1 ;;
              password)
                echo "We trust you have received the usual lecture from the local System Administrator." >&2
                tries=0
                while :; do
                  printf %s "${'$'}prompt" >&2
                  IFS= read -r pw || { echo "sudo: no password was provided" >&2; exit 1; }
                  [ "${'$'}pw" = "${'$'}FAKE_SUDO_PASSWORD" ] && break
                  tries=${'$'}((tries + 1))
                  if [ ${'$'}tries -ge 3 ]; then echo "sudo: 3 incorrect password attempts" >&2; exit 1; fi
                  echo "Sorry, try again." >&2
                done ;;
            esac
            FAKE_ROOT=1 exec "${'$'}@"
        """.trimIndent() + "\n"
    }
}
