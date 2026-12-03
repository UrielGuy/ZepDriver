package com.zepdriver.pinet.core

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TcpSubnetScannerTest {
    private fun ip(s: String) = InetAddress.getByName(s)
    private fun hosts(local: String, prefix: Int) =
        TcpSubnetScanner.hostAddresses(ip(local), prefix).map { it.hostAddress }

    @Test
    fun `finds listeners on the subnet and reads the banner`() {
        // All of 127.0.0.0/8 is loopback on Linux, so these bind without setup.
        val talker = ServerSocket(0, 50, ip("127.0.0.2"))
        val port = talker.localPort
        val preamble = ServerSocket(port, 50, ip("127.0.0.3"))
        val silent = ServerSocket(port, 50, ip("127.0.0.5"))
        fun serve(server: ServerSocket, greeting: String) = thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val socket = server.accept()
                    socket.getOutputStream().apply { write(greeting.toByteArray()); flush() }
                }
            }
        }
        serve(talker, "SSH-2.0-OpenSSH_9.2p1 Debian-2+deb12u3\r\n")
        serve(preamble, "Welcome\r\nSSH-2.0-Test\n")
        serve(silent, "")
        try {
            val started = System.nanoTime()
            val found = TcpSubnetScanner(bannerTimeoutMs = 300).scan(ip("127.0.0.1"), 29, port)
            assertEquals(
                listOf(
                    SshCandidate(ip("127.0.0.2"), "SSH-2.0-OpenSSH_9.2p1 Debian-2+deb12u3"),
                    SshCandidate(ip("127.0.0.3"), "SSH-2.0-Test"),
                    SshCandidate(ip("127.0.0.5"), null),
                ),
                found,
            )
            assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
        } finally {
            listOf(talker, preamble, silent).forEach { it.close() }
        }
    }

    @Test
    fun `host addresses skip network, broadcast and self`() {
        assertEquals(listOf("127.0.0.2", "127.0.0.3", "127.0.0.4", "127.0.0.5", "127.0.0.6"), hosts("127.0.0.1", 29))
        val tether = hosts("192.168.42.129", 24)
        assertEquals(253, tether.size)
        assertEquals("192.168.42.1", tether.first())
        assertEquals("192.168.42.254", tether.last())
        assertTrue("192.168.42.129" !in tether)
        assertEquals(1021, hosts("10.0.5.9", 22).size)
    }

    @Test
    fun `wide subnets shrink to the slash 24 around the local address`() {
        val wide = hosts("10.20.30.40", 8)
        assertEquals(253, wide.size)
        assertTrue(wide.all { it.startsWith("10.20.30.") })
    }

    @Test
    fun `tiny subnets and IPv6`() {
        assertEquals(listOf("10.0.0.2"), hosts("10.0.0.1", 30))
        assertEquals(listOf("10.0.0.1"), hosts("10.0.0.0", 31))
        assertEquals(emptyList(), hosts("10.0.0.1", 32))
        assertEquals(emptyList(), TcpSubnetScanner.hostAddresses(ip("fe80::1"), 64))
        assertEquals(emptyList(), TcpSubnetScanner().scan(ip("::1"), 128))
    }
}
