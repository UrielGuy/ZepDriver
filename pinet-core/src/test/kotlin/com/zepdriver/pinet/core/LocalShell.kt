package com.zepdriver.pinet.core

import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A [Shell] that runs commands on this machine instead of a Pi, for the
 * integration tests. [prefix] goes in front of every `sh -c`, for instance
 * `ip netns exec pi chroot /srv/trixie`. It must already be root: [exec]'s
 * sudo flag is not acted on.
 */
class LocalShell(
    private val prefix: List<String> = emptyList(),
    private val environment: Map<String, String> = emptyMap(),
) : Shell {
    @Volatile private var closed = false

    override val isConnected: Boolean get() = !closed

    @Synchronized
    override fun exec(command: String, sudo: Boolean, stdin: String?, timeoutMs: Long): ExecResult {
        if (closed) throw IOException("shell is closed")
        // The JVM encodes arguments in the locale's charset, which in a bare container is ASCII;
        // base64 gets names with accents through intact.
        val encoded = Base64.getEncoder().encodeToString(command.toByteArray(Charsets.UTF_8))
        val builder = ProcessBuilder(prefix + listOf("sh", "-c", "eval \"\$(echo $encoded | base64 -d)\""))
        builder.environment().putAll(environment)
        val process = builder.start()
        var stdout = ""
        var stderr = ""
        val out = thread { stdout = process.inputStream.bufferedReader(Charsets.UTF_8).readText() }
        val err = thread { stderr = process.errorStream.bufferedReader(Charsets.UTF_8).readText() }
        process.outputStream.use { if (stdin != null) it.write(stdin.toByteArray(Charsets.UTF_8)) }
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            throw IOException("timed out after $timeoutMs ms: $command")
        }
        out.join(5_000)
        err.join(5_000)
        return ExecResult(process.exitValue(), stdout, stderr)
    }

    override fun close() {
        closed = true
    }
}
