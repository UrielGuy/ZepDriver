package com.zepdriver.pinet.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NmDhcpFilesTest {
    private val full = DhcpServerConfig("10.42.0.100", "10.42.0.150", "12h", listOf("1.1.1.1", "9.9.9.9"), "camp.lan")

    @Test
    fun `settings for a device are tagged with its name`() {
        assertEquals("/etc/NetworkManager/dnsmasq-shared.d/pinet-dhcp-wlan0.conf", NmDhcpFiles.path("wlan0"))
        assertEquals(
            """
            |# Managed by the PiNet app: DHCP server settings for wlan0. Changes made here are overwritten.
            |dhcp-range=tag:wlan0,10.42.0.100,10.42.0.150
            |dhcp-host=*:*:*:*:*:*,tag:wlan0,12h
            |dhcp-option=tag:wlan0,option:dns-server,1.1.1.1,9.9.9.9
            |dhcp-option=tag:wlan0,option:domain-name,camp.lan
            |dhcp-option=tag:wlan0,option:domain-search,camp.lan
            |""".trimMargin(),
            NmDhcpFiles.render("wlan0", full),
        )
    }

    @Test
    fun `defaults carry no tag`() {
        assertEquals("/etc/NetworkManager/dnsmasq-shared.d/pinet-dhcp.conf", NmDhcpFiles.path(null))
        assertEquals(
            """
            |# Managed by the PiNet app: DHCP server settings for every shared network. Changes made here are overwritten.
            |dhcp-host=*:*:*:*:*:*,infinite
            |dhcp-option=option:dns-server,8.8.8.8
            |""".trimMargin(),
            NmDhcpFiles.render(null, DhcpServerConfig(leaseTime = "infinite", dnsServers = listOf("8.8.8.8"))),
        )
    }

    @Test
    fun `what is written reads back the same`() {
        val cases = listOf(
            "wlan0" to full,
            "wlan0" to DhcpServerConfig(rangeStart = "10.0.0.2", rangeEnd = "10.0.0.9"),
            "br-lan" to DhcpServerConfig(leaseTime = "7d"),
            null to DhcpServerConfig(leaseTime = "45m", dnsServers = listOf("8.8.8.8"), domain = "a.example"),
            null to DhcpServerConfig(domain = "lan"),
        )
        for ((device, config) in cases) assertEquals(config, NmDhcpFiles.parse(NmDhcpFiles.render(device, config)))
        assertTrue(NmDhcpFiles.isEmpty(NmDhcpFiles.parse("# only a comment\nunknown-line=1\n")))
    }

    @Test
    fun `settings dnsmasq would refuse or ignore are refused first`() {
        fun refused(device: String?, config: DhcpServerConfig, address: String? = "10.42.0.1/24") =
            assertFailsWith<PiCommandException>(config.toString()) { NmDhcpFiles.validate(device, config, address) }.message!!
        refused("wlan0", DhcpServerConfig(rangeStart = "10.42.0.100"))
        refused("wlan0", DhcpServerConfig("10.42.0.100", "10.42.0.50"))
        refused("wlan0", DhcpServerConfig("10.42.0.100", "10.42.0.x"))
        assertTrue("inside wlan0's network (10.42.0.1/24)" in refused("wlan0", DhcpServerConfig("10.42.1.100", "10.42.1.150")))
        assertTrue("Pi's own address" in refused("wlan0", DhcpServerConfig("10.42.0.1", "10.42.0.50")))
        assertTrue("cannot be a default" in refused(null, DhcpServerConfig("10.42.0.100", "10.42.0.150")))
        refused("wlan0", DhcpServerConfig(leaseTime = "soon"))
        refused("wlan0", DhcpServerConfig(leaseTime = "1h30m"))
        assertTrue("at least 2 minutes" in refused("wlan0", DhcpServerConfig(leaseTime = "90")))
        refused("wlan0", DhcpServerConfig(dnsServers = listOf("1.1.1.1", "dns.google")))
        refused("wlan0", DhcpServerConfig(domain = "bad domain"))
        refused("wlan0", DhcpServerConfig(domain = "x,dhcp-script=/tmp/evil"))
        refused("wlan0", DhcpServerConfig(domain = "x\ndhcp-script=/tmp/evil"))

        NmDhcpFiles.validate("wlan0", full, "10.42.0.1/24")
        // Without knowing the device's address the range is taken on trust.
        NmDhcpFiles.validate("wlan0", DhcpServerConfig("172.16.0.10", "172.16.0.20"), null)
        for (ok in listOf("2m", "120", "45m", "12h", "7d", "1w", "infinite")) NmDhcpFiles.validate(null, DhcpServerConfig(leaseTime = ok), null)
    }

    @Test
    fun `lease files are read, expired leases dropped`() {
        val leases = NmDhcpFiles.parseLeases(
            """
            |1000
            |#/var/lib/NetworkManager/dnsmasq-wlan0.leases
            |4600 AA:BB:CC:00:00:01 10.42.0.23 pixel-8 01:aa:bb:cc:00:00:01
            |999 aa:bb:cc:00:00:02 10.42.0.24 gone *
            |0 aa:bb:cc:00:00:03 10.42.0.25 * *
            |duid 00:01:00:01:2c:11:22:33:44:55:66:77:88:99
            |#/var/lib/NetworkManager/dnsmasq-br-lan.leases
            |2000 aa:bb:cc:00:00:04 192.168.50.7 * ff:00:11
            |""".trimMargin(),
        )
        assertEquals(
            listOf(
                DhcpLease("wlan0", "10.42.0.23", "aa:bb:cc:00:00:01", "pixel-8", 4600),
                DhcpLease("wlan0", "10.42.0.25", "aa:bb:cc:00:00:03", null, 0),
                DhcpLease("br-lan", "192.168.50.7", "aa:bb:cc:00:00:04", null, 2000),
            ),
            leases,
        )
        assertEquals(emptyList(), NmDhcpFiles.parseLeases("1000\n"))
        assertEquals(emptyList(), NmDhcpFiles.parseLeases(""))
    }

    /** The real dnsmasq, when this machine has one, accepts the files next to NetworkManager's own arguments. */
    @Test
    fun `dnsmasq accepts the files`(@TempDir dir: File) {
        val dnsmasq = listOf("/usr/sbin/dnsmasq", "/usr/bin/dnsmasq").firstOrNull { File(it).canExecute() }
        assumeTrue(dnsmasq != null, "dnsmasq is not installed")
        File(dir, "pinet-dhcp-wlan0.conf").writeText(NmDhcpFiles.render("wlan0", full))
        File(dir, "pinet-dhcp-br-lan.conf").writeText(NmDhcpFiles.render("br-lan", DhcpServerConfig(leaseTime = "infinite", domain = "x.example")))
        File(dir, "pinet-dhcp.conf").writeText(NmDhcpFiles.render(null, DhcpServerConfig(leaseTime = "45m", dnsServers = listOf("8.8.8.8"), domain = "lan")))
        val process = ProcessBuilder(
            dnsmasq, "--test", "--conf-file=/dev/null", "--no-hosts", "--bind-interfaces", "--except-interface=lo", "--strict-order",
            "--listen-address=10.42.0.1", "--dhcp-range=10.42.0.10,10.42.0.254,60m", "--conf-dir=${dir.absolutePath}",
        ).redirectErrorStream(true).start()
        val said = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), said)
        assertTrue("syntax check OK" in said, said)
    }
}
