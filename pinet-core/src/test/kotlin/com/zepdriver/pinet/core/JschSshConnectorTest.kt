package com.zepdriver.pinet.core

import org.apache.sshd.server.auth.keyboard.UserAuthKeyboardInteractiveFactory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JschSshConnectorTest {
    @TempDir
    lateinit var dir: Path
    private lateinit var server: TestSshServer
    private val connector = JschSshConnector()
    private val shells = mutableListOf<Shell>()

    @BeforeEach
    fun start() {
        TestSshServer.SUDO_PASSWORD = TestSshServer.PASSWORD
        server = TestSshServer(dir)
    }

    @AfterEach
    fun stop() {
        shells.forEach { it.close() }
        server.close()
    }

    private fun connect(
        target: SshTarget = server.target(),
        verifier: HostKeyVerifier = HostKeyVerifier { true },
        socketFactory: SocketFactory? = null,
    ): Shell = connector.connect(target, verifier, socketFactory, 5_000).also { shells += it }

    @Test
    fun `exec returns stdout, stderr and exit code separately`() {
        val shell = connect()
        val result = shell.exec("echo out; echo err >&2; exit 3")
        assertEquals(ExecResult(3, "out\n", "err\n"), result)
        assertFalse(result.ok)
        assertTrue(shell.exec("true").ok)
        assertTrue(shell.isConnected)
    }

    @Test
    fun `command runs with sh semantics and survives quoting`() {
        val result = connect().exec("""for w in "it's" 'a "b"'; do printf '%s|' "${'$'}w"; done; echo ${'$'}((2 + 3))""")
        assertEquals("it's|a \"b\"|5\n", result.stdout)
    }

    @Test
    fun `stdin reaches the command and then ends`() {
        val shell = connect()
        assertEquals("line one\nline two", shell.exec("cat", stdin = "line one\nline two").stdout)
        assertEquals("", shell.exec("cat").stdout)
        val big = "0123456789abcdef".repeat(40_000)
        assertEquals(big.length.toString(), shell.exec("wc -c", stdin = big).stdout.trim())
    }

    @Test
    fun `wrong password is an auth failure`() {
        assertFailsWith<AuthFailedException> { connect(server.target(password = "nope")) }
    }

    @Test
    fun `keyboard-interactive is answered with the password`() {
        server.close()
        server = TestSshServer(dir, listOf(UserAuthKeyboardInteractiveFactory.INSTANCE))
        assertEquals("hi\n", connect().exec("echo hi").stdout)
        assertFailsWith<AuthFailedException> { connect(server.target(password = "nope")) }
    }

    @Test
    fun `verifier sees the OpenSSH fingerprint and can reject`() {
        var seen: HostKey? = null
        connect(verifier = { seen = it; true })
        val key = seen!!
        assertEquals("127.0.0.1", key.host)
        assertEquals(server.keyType, key.type)
        assertEquals(server.fingerprint, key.fingerprint)
        assertTrue(Regex("SHA256:[A-Za-z0-9+/]{43}").matches(key.fingerprint), key.fingerprint)

        val rejected = assertFailsWith<HostKeyRejectedException> { connect(verifier = { false }) }
        assertEquals(key, rejected.key)
    }

    @Test
    fun `fingerprint of a known key matches ssh-keygen`() {
        // A throwaway key; the expected value is what `ssh-keygen -lf` prints for it.
        val blob = java.util.Base64.getDecoder()
            .decode("AAAAC3NzaC1lZDI1NTE5AAAAILfHf75teB+GEM+amPg8bHH1CZQBzr5hWliahEy5vm0F")
        assertEquals("ssh-ed25519", keyBlobType(blob))
        assertEquals(KNOWN_FINGERPRINT, sha256Fingerprint(blob))
    }

    @Test
    fun `socket factory is used`() {
        val made = AtomicInteger()
        val factory = object : SocketFactory() {
            override fun createSocket(): Socket = Socket().also { made.incrementAndGet() }
            override fun createSocket(host: String?, port: Int): Socket = error("unused")
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = error("unused")
            override fun createSocket(host: InetAddress?, port: Int): Socket = error("unused")
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                error("unused")
        }
        assertTrue(connect(socketFactory = factory).exec("true").ok)
        assertEquals(1, made.get())
    }

    @Test
    fun `nothing listening is a plain IOException`() {
        val e = assertFailsWith<IOException> { connect(server.target().copy(port = 1)) }
        assertFalse(e is AuthFailedException || e is HostKeyRejectedException)
    }

    @Test
    fun `timeout throws and leaves the session usable`() {
        val shell = connect()
        val started = System.nanoTime()
        assertFailsWith<IOException> { shell.exec("sleep 20", timeoutMs = 300) }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
        // A command that never reads its (large) stdin must time out too.
        assertFailsWith<IOException> { shell.exec("sleep 20", stdin = "x".repeat(8_000_000), timeoutMs = 300) }
        assertEquals("ok\n", shell.exec("echo ok").stdout)
    }

    @Test
    fun `dropped connection throws and isConnected turns false`() {
        val shell = connect()
        thread { Thread.sleep(300); server.close() }
        assertFailsWith<IOException> { shell.exec("sleep 20", timeoutMs = 10_000) }
        assertFalse(shell.isConnected)
        assertFailsWith<IOException> { shell.exec("true") }
    }

    @Test
    fun `close is idempotent and aborts a running command`() {
        val shell = connect()
        thread { Thread.sleep(300); shell.close() }
        assertFailsWith<IOException> { shell.exec("sleep 20", timeoutMs = 10_000) }
        shell.close()
        assertFalse(shell.isConnected)
    }

    @Test
    fun `commands from several threads run one at a time`() {
        val shell = connect()
        val log = dir.resolve("order.log")
        val threads = (1..6).map { i ->
            thread { shell.exec("echo start >> $log; sleep 0.1; echo end >> $log; echo $i") }
        }
        threads.forEach { it.join() }
        assertEquals(List(6) { listOf("start", "end") }.flatten(), Files.readAllLines(log))
    }

    @Test
    fun `passwordless sudo runs as root with stdin and stderr intact`() {
        server.sudoMode = "nopasswd"
        val result = connect().exec("echo \"root=\$FAKE_ROOT\"; cat; echo err >&2; exit 4", sudo = true, stdin = "data\n")
        assertEquals(ExecResult(4, "root=1\ndata\n", "err\n"), result)
    }

    @Test
    fun `sudo that asks gets the password, off the command line, and stdin stays intact`() {
        server.sudoMode = "password"
        val shell = connect()
        val result = shell.exec("echo \"root=\$FAKE_ROOT\"; cat; echo err >&2", sudo = true, stdin = "data\nmore")
        // No lecture, no prompt, no marker in stderr; no password in stdout.
        assertEquals(ExecResult(0, "root=1\ndata\nmore", "err\n"), result)
        assertEquals(ExecResult(0, "", ""), shell.exec("cat", sudo = true))
        assertFalse(Files.readString(server.sudoLog).contains("raspberry"))
    }

    @Test
    fun `sudo rejecting the password is a PiCommandException`() {
        server.sudoMode = "password"
        TestSshServer.SUDO_PASSWORD = "something else"
        val shell = connect()
        val e = assertFailsWith<PiCommandException> { shell.exec("echo never", sudo = true, stdin = "data") }
        assertTrue("did not accept the password" in e.message!!, e.message)
        assertFalse(e.result!!.stdout.contains("never"))
        assertFalse(e.message!!.contains("pinet-sudo"))
        // sudo was asked once, not three times, and the session is still fine.
        assertEquals(1, Files.readAllLines(server.sudoLog).size)
        assertTrue(shell.exec("true").ok)
    }

    @Test
    fun `user outside sudoers is a PiCommandException`() {
        server.sudoMode = "notsudoer"
        val e = assertFailsWith<PiCommandException> { connect().exec("echo never", sudo = true) }
        assertTrue("not allowed to use sudo" in e.message!!, e.message)
    }

    @Test
    fun `missing sudo is a PiCommandException`() {
        server.sudoMode = "missing"
        val e = assertFailsWith<PiCommandException> { connect().exec("echo never", sudo = true) }
        assertTrue("not installed" in e.message!!, e.message)
    }

    @Test
    fun `root needs no sudo`() {
        server.sudoMode = "missing"
        server.uid = 0
        val result = connect().exec("echo \"root=\$FAKE_ROOT\"; cat", sudo = true, stdin = "in")
        assertEquals(ExecResult(0, "root=\nin", ""), result)
        assertFalse(Files.exists(server.sudoLog))
    }

    @Test
    fun `sudo command line never contains the password and quotes the command`() {
        val line = sudoCommandLine("echo 'a b'", "P:", "S:")
        assertEquals(
            """sudo -S -p 'P:' -- sh -c 'printf %s "${'$'}1" >&2; exec sh -c "${'$'}2"' sh 'S:' 'echo '\''a b'\'''""",
            line,
        )
    }

    @Test
    fun `sudo gate splits sudo chatter from command stderr across chunk boundaries`() {
        val gate = SudoGate("P:", "S:")
        val err = java.io.ByteArrayOutputStream()
        gate.commandStderr = err
        for (chunk in listOf("lecture\nP", ":", "Sorry\nP:S", ":real ", "stderr P: S:")) gate.write(chunk.toByteArray())
        assertTrue(gate.started)
        assertEquals(SudoGate.Event.STARTED, gate.await(0))
        assertEquals("lecture\nP:Sorry\nP:", gate.preamble())
        assertEquals("real stderr P: S:", err.toString())
    }

    private companion object {
        const val KNOWN_FINGERPRINT = "SHA256:sDYpfbQMuiV6RcV0i0eVo6F5Bu5mX7lJMr+uWCrpll8"
    }
}
