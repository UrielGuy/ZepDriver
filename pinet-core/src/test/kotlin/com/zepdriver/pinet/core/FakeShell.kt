package com.zepdriver.pinet.core

import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * A [Shell] that plays back a script: each [exec] must be exactly the next
 * expected command (text, sudo flag and stdin), and gets the canned result.
 */
class FakeShell : Shell {
    private class Step(val command: String, val sudo: Boolean, val stdin: String?, val result: () -> ExecResult)

    private val steps = ArrayDeque<Step>()
    private var count = 0

    override val isConnected: Boolean = true

    fun expect(command: String, sudo: Boolean = false, stdin: String? = null, stdout: String = "", stderr: String = "", exit: Int = 0) {
        steps.add(Step(command, sudo, stdin) { ExecResult(exit, stdout, stderr) })
    }

    /** Expects [command] and has it end in [thrown], as a real shell does when sudo refuses or the link drops. */
    fun expectThrowing(command: String, sudo: Boolean = false, thrown: Exception) {
        steps.add(Step(command, sudo, null) { throw thrown })
    }

    override fun exec(command: String, sudo: Boolean, stdin: String?, timeoutMs: Long): ExecResult {
        count++
        val step = steps.removeFirstOrNull() ?: fail("command #$count was not expected: $command")
        assertEquals(step.command, command, "command #$count")
        assertEquals(step.sudo, sudo, "sudo flag of command #$count: $command")
        assertEquals(step.stdin, stdin, "stdin of command #$count: $command")
        return step.result()
    }

    fun assertDone() {
        if (steps.isNotEmpty()) fail("${steps.size} expected command(s) never ran, first: ${steps.first().command}")
    }

    override fun close() {}
}
