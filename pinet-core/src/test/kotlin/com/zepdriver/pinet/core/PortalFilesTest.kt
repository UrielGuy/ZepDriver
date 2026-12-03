package com.zepdriver.pinet.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PortalFilesTest {
    private val wlan = PortalFiles.Entry(PortalConfig("wlan0", 8080, "/welcome?from=portal&x=a b"), 47080, 47053)
    private val bridge = PortalFiles.Entry(PortalConfig("br-lan", 80, "/", catchAllDns = false), 47081, null)

    @Test
    fun `helper ports are kept when possible and never clash`() {
        assertEquals(wlan, PortalFiles.allocate(wlan.config, emptyList()))
        // Changing a portal keeps its ports.
        val moved = wlan.config.copy(path = "/other")
        assertEquals(PortalFiles.Entry(moved, 47080, 47053), PortalFiles.allocate(moved, listOf(wlan, bridge)))
        // A second device gets the next free ones.
        assertEquals(bridge, PortalFiles.allocate(bridge.config, listOf(wlan)))
        assertEquals(
            PortalFiles.Entry(PortalConfig("eth0", 9000), 47082, 47054),
            PortalFiles.allocate(PortalConfig("eth0", 9000), listOf(wlan, bridge)),
        )
        // Turning catch-all DNS on later adds a DNS port; an app that takes a helper port pushes the helper aside.
        assertEquals(47054, PortalFiles.allocate(bridge.config.copy(catchAllDns = true), listOf(wlan, bridge)).dnsListen)
        assertEquals(PortalFiles.Entry(PortalConfig("wlan0", 47080), 47081, 47053), PortalFiles.allocate(PortalConfig("wlan0", 47080), listOf(wlan)))
        assertEquals(47082, PortalFiles.allocate(PortalConfig("eth0", 47080), listOf(wlan, bridge.copy(config = bridge.config.copy(port = 47081)))).httpListen)
    }

    @Test
    fun `portal files read back the same`() {
        assertEquals(
            """
            |# Managed by the PiNet app: captive portal on wlan0. Changes made here are overwritten.
            |DEVICE=wlan0
            |PORT=8080
            |URL_PATH=/welcome?from=portal&x=a b
            |HTTP_LISTEN=47080
            |DNS_LISTEN=47053
            |DNS_ANSWER=192.0.2.1
            |""".trimMargin(),
            PortalFiles.renderConf(wlan),
        )
        assertEquals(wlan, PortalFiles.parseConf(PortalFiles.renderConf(wlan)))
        assertEquals(bridge, PortalFiles.parseConf(PortalFiles.renderConf(bridge)))
        assertNull(PortalFiles.parseConf("# half a file\nDEVICE=wlan0\n"))
        val listing = "#file /etc/pinet/portal/wlan0.conf\n${PortalFiles.renderConf(wlan)}#file /etc/pinet/portal/br-lan.conf\n${PortalFiles.renderConf(bridge)}"
        assertEquals(listOf(bridge, wlan), PortalFiles.parseConfs(listing))
        assertEquals(emptyList(), PortalFiles.parseConfs(""))
    }

    @Test
    fun `settings are checked`() {
        PortalFiles.validate(wlan.config)
        for (bad in listOf(
            wlan.config.copy(device = "wlan0\"; drop"), wlan.config.copy(port = 0), wlan.config.copy(port = 65536),
            wlan.config.copy(path = "welcome"), wlan.config.copy(path = "/a\nPORT=1"), wlan.config.copy(path = ""),
        )) {
            assertFailsWith<PiCommandException>(bad.toString()) { PortalFiles.validate(bad) }
        }
    }

    private val expectedRules = """
        |# Managed by the PiNet app: captive portal firewall rules. Changes made here are overwritten.
        |table ip pinet_portal
        |delete table ip pinet_portal
        |table ip pinet_portal {
        |	chain prerouting {
        |		type nat hook prerouting priority dstnat; policy accept;
        |		iifname "br-lan" tcp dport 80 fib daddr type != local redirect to :47081
        |		iifname "wlan0" tcp dport 80 redirect to :47080
        |		iifname "wlan0" udp dport 53 redirect to :47053
        |	}
        |	chain forward {
        |		type filter hook forward priority filter; policy accept;
        |		iifname "wlan0" ip daddr 192.0.2.1 meta l4proto tcp reject with tcp reset
        |		iifname "wlan0" ip daddr 192.0.2.1 reject
        |	}
        |}
        |""".trimMargin()

    @Test
    fun `firewall rules send web and DNS traffic to the helper`() {
        assertEquals(expectedRules, PortalFiles.renderRules(listOf(bridge, wlan)))
    }

    /** The real nft, when this machine has one and we are root, accepts the rules (checked, not loaded). */
    @Test
    fun `nft accepts the rules`(@TempDir dir: File) {
        val nft = listOf("/usr/sbin/nft", "/sbin/nft").firstOrNull { File(it).canExecute() }
        assumeTrue(nft != null && System.getProperty("user.name") == "root", "needs nft and root")
        val file = File(dir, "pinet-portal.nft").apply { writeText(PortalFiles.renderRules(listOf(bridge, wlan))) }
        val process = ProcessBuilder(nft, "-c", "-f", file.absolutePath).redirectErrorStream(true).start()
        val said = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), said)
    }

    @Test
    fun `the unit loads the rules as root and runs the helper as nobody in particular`() {
        val unit = PortalFiles.renderUnit("/usr/sbin/nft", "/usr/bin/python3")
        assertContains(unit, "ExecStartPre=+/usr/sbin/nft -f /etc/pinet/portal/pinet-portal.nft\n")
        assertContains(unit, "ExecStart=/usr/bin/python3 /usr/local/lib/pinet/portal-redirect.py /etc/pinet/portal\n")
        assertContains(unit, "ExecStopPost=-+/usr/sbin/nft delete table ip pinet_portal\n")
        assertContains(unit, "DynamicUser=yes\n")
        assertContains(unit, "[Install]\nWantedBy=multi-user.target\n")
        assertTrue(unit.startsWith("# Managed by the PiNet app."))
    }

    /**
     * Runs the helper itself under python3, on loopback ports, and talks to it
     * as a phone would once the firewall has steered its traffic there.
     */
    @Test
    fun `the helper redirects every request and answers every name`(@TempDir dir: File) {
        val python = listOf("/usr/bin/python3", "/usr/local/bin/python3").firstOrNull { File(it).canExecute() }
        assumeTrue(python != null, "python3 is not installed")
        val httpPort = ServerSocket(0).use { it.localPort }
        val dnsPort = DatagramSocket(0).use { it.localPort }
        val script = File(dir, "portal-redirect.py").apply { writeText(PORTAL_REDIRECT_PY) }
        val confDir = File(dir, "portal").apply { mkdirs() }
        File(confDir, "wlan0.conf").writeText(PortalFiles.renderConf(wlan.copy(httpListen = httpPort, dnsListen = dnsPort)))
        File(confDir, "pinet-portal.nft").writeText("not a portal file")

        val helper = ProcessBuilder(python, script.absolutePath, confDir.absolutePath).redirectErrorStream(true).start()
        try {
            val wanted = "http://127.0.0.1:8080/welcome?from=portal&x=a%20b"
            fun request(method: String, path: String): HttpURLConnection {
                var last: Exception? = null
                repeat(50) {
                    try {
                        val c = URI("http://127.0.0.1:$httpPort$path").toURL().openConnection() as HttpURLConnection
                        c.instanceFollowRedirects = false
                        c.requestMethod = method
                        c.setRequestProperty("Host", "connectivitycheck.gstatic.com")
                        c.connectTimeout = 2_000
                        c.readTimeout = 2_000
                        if (method == "POST") {
                            c.doOutput = true
                            c.outputStream.use { it.write("x=1".toByteArray()) }
                        }
                        c.responseCode
                        return c
                    } catch (e: Exception) {
                        last = e
                        Thread.sleep(100) // still starting
                    }
                }
                throw AssertionError("the helper never answered: ${if (helper.isAlive) "" else helper.inputStream.bufferedReader().readText()}", last)
            }
            for ((method, path) in listOf("GET" to "/generate_204", "GET" to "/hotspot-detect.html", "HEAD" to "/connecttest.txt", "POST" to "/login", "GET" to "/")) {
                val c = request(method, path)
                assertEquals(302, c.responseCode, "$method $path")
                assertEquals(wanted, c.getHeaderField("Location"))
                assertEquals("no-store", c.getHeaderField("Cache-Control"))
                c.disconnect()
            }

            // A plain "A connectivitycheck.gstatic.com" query, and an AAAA one.
            fun query(type: Int): ByteArray {
                val name = "connectivitycheck.gstatic.com".split('.').flatMap { listOf(it.length.toByte()) + it.toByteArray().toList() }
                val q = byteArrayOf(0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0) + name.toByteArray() + byteArrayOf(0, 0, type.toByte(), 0, 1)
                DatagramSocket().use { socket ->
                    socket.soTimeout = 2_000
                    socket.send(DatagramPacket(q, q.size, InetAddress.getLoopbackAddress(), dnsPort))
                    val buffer = ByteArray(512)
                    val reply = DatagramPacket(buffer, buffer.size)
                    socket.receive(reply)
                    assertEquals(q.toList().subList(12, q.size), buffer.toList().subList(12, q.size), "the question is echoed")
                    return buffer.copyOf(reply.length)
                }
            }
            val a = query(1)
            assertEquals(listOf<Byte>(0x12, 0x34), a.take(2), "same query ID")
            assertEquals(0x85.toByte(), a[2], "a response, authoritative, recursion asked for")
            assertEquals(0, a[3].toInt() and 0x0F, "no error")
            assertEquals(1, a[7].toInt(), "one answer")
            assertEquals(listOf(192, 0, 2, 1), a.takeLast(4).map { it.toInt() and 0xFF })
            val aaaa = query(28)
            assertEquals(0, aaaa[3].toInt() and 0x0F, "no error")
            assertEquals(0, aaaa[7].toInt(), "and no answer: there is no IPv6 to offer")
        } finally {
            helper.destroy()
            helper.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `the helper script survives being a Kotlin string`() {
        assertTrue(PORTAL_REDIRECT_PY.startsWith("#!/usr/bin/env python3\n"))
        assertTrue(PORTAL_REDIRECT_PY.endsWith("    main()\n"))
        assertTrue("\t" !in PORTAL_REDIRECT_PY)
    }
}
