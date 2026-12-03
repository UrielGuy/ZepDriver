package com.zepdriver.pinet.core

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [NmPiNetwork] against a scripted shell: the exact commands it sends, and
 * what it makes of their output. The files under fixtures/nm-* are what
 * NetworkManager 1.42.4 (Bookworm's) and 1.52.0 really printed, captured by
 * NmPiNetworkIntegrationTest.captureFixtures; Wi-Fi scan output is written by
 * hand after nmcli's documented format, as no radio was at hand.
 */
class NmPiNetworkTest {
    private val shell = FakeShell()
    private val pi = NmPiNetwork(shell)

    private fun fixture(version: String, name: String): String =
        javaClass.getResource("/fixtures/nm-$version/$name")!!.readText()

    private val net0 = "e8a0edc4-471a-4cbf-b799-79fd257ac02e" // shared, on veth0
    private val net1 = "183b06e9-3353-47b6-885a-b07e15392fa2" // manual, on veth1
    private val uplink = "3d24e6f3-fe74-48d7-82ae-4bc8d90fe827" // the management link, mgmt0
    private val wifi = "46cda5f6-1c7d-40e8-8e60-6aa7b3c22f42" // client profile for Café: "Zep" \net on wlan0
    private val ap = "198fec02-8d96-4af7-a0f2-9fc1866d123c" // pinet-ap-wlan0
    private val fresh = "11111111-2222-3333-4444-555555555555"

    private fun expectProfiles() = shell.expect(NmPiNetwork.PROFILES_COMMAND, stdout = fixture("1.42.4", "profiles.txt"))
    private fun expectDevices() = shell.expect(NmPiNetwork.DEVICES_COMMAND, stdout = fixture("1.42.4", "devices.txt"))
    private fun added(name: String) = "Connection '$name' ($fresh) successfully added.\n"

    // ---------------------------------------------------------------- probe

    @ParameterizedTest
    @ValueSource(strings = ["1.42.4", "1.52.0"])
    fun `probe reads a healthy Pi`(version: String) {
        shell.expect(NmPiNetwork.PROBE_COMMAND, stdout = fixture(version, "probe.txt"))
        shell.expect("true", sudo = true)
        val info = pi.probe()
        assertEquals("vm", info.hostname)
        assertEquals(version, info.networkManagerVersion)
        assertEquals("mgmt0", info.managementDevice)
        assertTrue(info.sudoWorks)
        assertEquals(emptyList(), info.problems)
        shell.assertDone()
    }

    @Test
    fun `probe reports what stands in the way`() {
        shell.expect(
            NmPiNetwork.PROBE_COMMAND,
            stdout = """
                hostname=zep
                model=Raspberry Pi 4 Model B Rev 1.4
                os=Debian GNU/Linux 12 (bookworm)
                ssh=fe80::1%wlan0 50000 fe80::ba27:ebff:fe00:1%wlan0 22
                have=nmcli
                have=python3
                have=systemctl
                nm=running:1.42.4
                country=00
                rfkill=bluetooth:0:0
                rfkill=wlan:1:0
                addr=3: wlan0    inet6 fe80::ba27:ebff:fe00:1/64 scope link noprefixroute \       valid_lft forever preferred_lft forever
                dev=wlan0:wifi
                dev=eth0:ethernet
            """.trimIndent(),
        )
        shell.expectThrowing("true", sudo = true, thrown = PiCommandException("The user pi is not allowed to use sudo on the Pi."))
        val info = pi.probe()
        assertEquals("Raspberry Pi 4 Model B Rev 1.4", info.model)
        assertEquals("Debian GNU/Linux 12 (bookworm)", info.os)
        assertEquals("wlan0", info.managementDevice)
        assertEquals(false, info.sudoWorks)
        assertEquals(4, info.problems.size, info.problems.toString())
        assertTrue(info.problems.any { "sudo" in it })
        assertTrue(info.problems.any { "rfkill" in it && "country" in it })
        assertTrue(info.problems.any { "dnsmasq" in it })
        assertTrue(info.problems.any { "nftables" in it && "python3" !in it })
    }

    @Test
    fun `probe tells an old system from a missing NetworkManager`() {
        shell.expect(NmPiNetwork.PROBE_COMMAND, stdout = "hostname=old\nos=Raspbian GNU/Linux 11 (bullseye)\nssh=\nhave=nft\nhave=python3\nhave=systemctl\nnm=\n")
        shell.expect("true", sudo = true)
        val missing = pi.probe()
        assertNull(missing.networkManagerVersion)
        assertNull(missing.managementDevice)
        assertTrue(missing.problems.single().startsWith("NetworkManager is not installed"))

        shell.expect(NmPiNetwork.PROBE_COMMAND, stdout = "have=nmcli\nhave=dnsmasq\nhave=nft\nhave=python3\nhave=systemctl\nnm=not running:unknown\n")
        shell.expect("true", sudo = true)
        assertTrue(pi.probe().problems.single().startsWith("NetworkManager is installed but not running"))

        shell.expect(NmPiNetwork.PROBE_COMMAND, stdout = "have=nmcli\nhave=dnsmasq\nhave=nft\nhave=python3\nhave=systemctl\nnm=running:1.30.6\n")
        shell.expect("true", sudo = true)
        assertTrue(pi.probe().problems.single().startsWith("NetworkManager 1.30.6 is older than 1.42"))
    }

    // ---------------------------------------------------- devices, profiles

    @ParameterizedTest
    @ValueSource(strings = ["1.42.4", "1.52.0"])
    fun `devices are read from nmcli`(version: String) {
        shell.expect(NmPiNetwork.DEVICES_COMMAND, stdout = fixture(version, "devices.txt"))
        val devices = pi.devices()
        assertEquals(listOf("veth0", "veth1", "mgmt0", "lo"), devices.map { it.name })
        val veth1 = devices[1]
        assertEquals(DeviceType.ETHERNET, veth1.type)
        assertEquals("connected", veth1.state)
        assertEquals("it-net1", veth1.connection)
        assertEquals(listOf("192.168.10.2/24", "192.168.9.2/24"), veth1.ipv4)
        assertEquals("192.168.9.1", veth1.gateway)
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), veth1.dns)
        assertEquals(17, veth1.mac!!.length)
        assertEquals(listOf("mgmt0"), devices.filter { it.isManagementLink }.map { it.name })
        assertNull(devices[0].gateway)
        val lo = devices[3]
        assertEquals(DeviceType.LOOPBACK, lo.type)
        // 1.42 leaves loopback alone; 1.52 shows it as an outside connection.
        assertEquals(if (version == "1.42.4") "disconnected" else "connected (externally)", lo.state)
        if (version == "1.42.4") assertNull(lo.connection)
    }

    @Test
    fun `a failing nmcli is reported in plain words`() {
        shell.expect(NmPiNetwork.DEVICES_COMMAND, stdout = "ssh=\n", stderr = "Error: NetworkManager is not running.\n", exit = 8)
        val e = assertFailsWith<PiCommandException> { pi.devices() }
        assertEquals("Could not list the Pi's network devices: NetworkManager is not running on the Pi.", e.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["1.42.4", "1.52.0"])
    fun `profiles are read from nmcli`(version: String) {
        shell.expect(NmPiNetwork.PROFILES_COMMAND, stdout = fixture(version, "profiles.txt"))
        val profiles = pi.connections()
        // 1.52 also lists a loopback profile, which is left out.
        assertEquals(listOf("it-net0", "it-net1", "uplink", "Café: \"Zep\" \\net", "pinet-ap-wlan0"), profiles.map { it.name })
        val shared = profiles[0]
        assertEquals("802-3-ethernet", shared.type)
        assertEquals("veth0", shared.device)
        assertTrue(shared.active && shared.autoconnect)
        assertEquals(Ipv4Config(Ipv4Method.SHARED, "10.77.0.1/24"), shared.ipv4)
        assertEquals(Ipv4Config(Ipv4Method.MANUAL, "192.168.9.2/24", "192.168.9.1", listOf("1.1.1.1", "8.8.8.8")), profiles[1].ipv4)
        val client = profiles[3]
        assertEquals("Café: \"Zep\" \\net", client.ssid)
        assertEquals("wlan0", client.device)
        assertEquals(false, client.active)
        assertEquals(false, client.isAccessPoint)
        assertEquals(Ipv4Config(Ipv4Method.AUTO), client.ipv4)
        assertTrue(profiles[4].isAccessPoint)
        assertEquals("Zep Car: 1", profiles[4].ssid)
        assertNull(shared.ssid)
    }

    // --------------------------------------------------------- Wi-Fi client

    private val scanList = "$N -t -f IN-USE,BSSID,SSID,CHAN,FREQ,SIGNAL,SECURITY device wifi list"
    private val scanOutput = """
        | :AA\:BB\:CC\:00\:00\:01:Camp\: Net \\o/:6:2437 MHz:55:WPA2
        |*:AA\:BB\:CC\:00\:00\:02:Camp\: Net \\o/:36:5180 MHz:40:WPA2
        | :AA\:BB\:CC\:00\:00\:03:Camp\: Net \\o/:1:2412 MHz:90:WPA2
        | :AA\:BB\:CC\:00\:00\:04::11:2462 MHz:99:WPA2
        | :AA\:BB\:CC\:00\:00\:05:Open Playa:11:2462 MHz:70:
        | :AA\:BB\:CC\:00\:00\:06:Open Playa:1:2412 MHz:80:--
        | :AA\:BB\:CC\:00\:00\:07:New:149:5745 MHz:60:WPA2 WPA3
        |""".trimMargin()

    @Test
    fun `scan keeps one entry per network and unescapes names`() {
        shell.expect("$scanList ifname 'wlan0' --rescan yes", sudo = true, stdout = scanOutput)
        val networks = pi.wifiScan("wlan0")
        assertEquals(
            listOf(
                WifiNetwork("Camp: Net \\o/", "AA:BB:CC:00:00:02", 40, "WPA2", 36, 5180, inUse = true),
                WifiNetwork("Open Playa", "AA:BB:CC:00:00:06", 80, "", 1, 2412, inUse = false),
                WifiNetwork("New", "AA:BB:CC:00:00:07", 60, "WPA2 WPA3", 149, 5745, inUse = false),
            ),
            networks,
        )
        assertTrue(networks[1].isOpen)
        shell.assertDone()
    }

    @Test
    fun `scan falls back to the last results when the radio will not scan`() {
        shell.expect("$scanList --rescan yes", sudo = true, stderr = "Error: Scanning not allowed while unavailable or activating.\n", exit = 1)
        shell.expect("$scanList --rescan no", stdout = scanOutput)
        assertEquals(3, pi.wifiScan().size)
        shell.expect("$scanList --rescan no", stdout = "")
        assertEquals(emptyList(), pi.wifiScan(rescan = false))
        shell.assertDone()
    }

    @Test
    fun `joining with a password hands it over on stdin and replaces the saved profile`() {
        val ssid = "Café: \"Zep\" \\net"
        val quoted = "'Café: \"Zep\" \\net'"
        expectProfiles()
        shell.expect("$N -t -f SSID,SECURITY device wifi list ifname 'wlan0' --rescan no", stdout = "Café\\: \"Zep\" \\\\net:WPA2\nOther:WPA3\n")
        shell.expect("$N connection add type wifi ifname 'wlan0' con-name $quoted ssid $quoted $SEC.key-mgmt wpa-psk", sudo = true, stdout = added(ssid))
        shell.expect("$N --wait 45 connection up $fresh ifname 'wlan0' passwd-file /dev/stdin", sudo = true, stdin = "$SEC.psk:it's a secret\n")
        shell.expect("$N -s -t -f $SEC.psk connection show $fresh", sudo = true, stdout = "$SEC.psk:it's a secret\n")
        shell.expect("$N connection delete $wifi", sudo = true)
        pi.wifiConnect("wlan0", ssid, "it's a secret")
        shell.assertDone()
    }

    @Test
    fun `a wrong password leaves nothing behind and keeps the saved profile`() {
        expectProfiles()
        shell.expect("$N -t -f SSID,SECURITY device wifi list ifname 'wlan0' --rescan no", stdout = "")
        shell.expect(
            "$N connection add type wifi ifname 'wlan0' con-name 'Hidden One' ssid 'Hidden One' 802-11-wireless.hidden yes $SEC.key-mgmt wpa-psk",
            sudo = true, stdout = added("Hidden One"),
        )
        shell.expect(
            "$N --wait 45 connection up $fresh ifname 'wlan0' passwd-file /dev/stdin", sudo = true, stdin = "$SEC.psk:wrong pass\n",
            stderr = "Error: Connection activation failed: Secrets were required, but not provided.\n" +
                "Hint: use 'journalctl -xe NM_CONNECTION=$fresh + NM_DEVICE=wlan0' to get more details.\n",
            exit = 4,
        )
        shell.expect("$N connection delete $fresh", sudo = true)
        val e = assertFailsWith<PiCommandException> { pi.wifiConnect("wlan0", "Hidden One", "wrong pass", hidden = true) }
        assertEquals("Could not join “Hidden One”: the password was not accepted.", e.message)
        shell.assertDone()
    }

    @Test
    fun `a WPA3-only network is joined with SAE`() {
        expectProfiles()
        shell.expect("$N -t -f SSID,SECURITY device wifi list ifname 'wlan0' --rescan no", stdout = "New:WPA3\nNew:WPA3\n")
        shell.expect("$N connection add type wifi ifname 'wlan0' con-name 'New' ssid 'New' $SEC.key-mgmt sae", sudo = true, stdout = added("New"))
        shell.expect("$N --wait 45 connection up $fresh ifname 'wlan0' passwd-file /dev/stdin", sudo = true, stdin = "$SEC.psk:password1\n")
        // Should NetworkManager not have kept the password, it is stored the other way.
        shell.expect("$N -s -t -f $SEC.psk connection show $fresh", sudo = true, stdout = "")
        shell.expect("IFS= read -r p; $N connection modify $fresh $SEC.psk \"\$p\"", sudo = true, stdin = "password1\n")
        pi.wifiConnect("wlan0", "New", "password1")
        shell.assertDone()
    }

    @Test
    fun `a password the passwd-file cannot carry is stored first`() {
        expectProfiles()
        shell.expect("$N -t -f SSID,SECURITY device wifi list ifname 'wlan0' --rescan no", stdout = "")
        shell.expect("$N connection add type wifi ifname 'wlan0' con-name 'Net' ssid 'Net' $SEC.key-mgmt wpa-psk", sudo = true, stdout = added("Net"))
        shell.expect("IFS= read -r p; $N connection modify $fresh $SEC.psk \"\$p\"", sudo = true, stdin = "back\\slash \n")
        shell.expect("$N --wait 45 connection up $fresh ifname 'wlan0'", sudo = true)
        shell.expect("$N -s -t -f $SEC.psk connection show $fresh", sudo = true, stdout = "$SEC.psk:back\\slash \n")
        pi.wifiConnect("wlan0", "Net", "back\\slash ")
        shell.assertDone()
    }

    @Test
    fun `joining without a password reuses the saved profile, or makes an open one`() {
        expectProfiles()
        shell.expect("$N --wait 45 connection up $wifi ifname 'wlan0'", sudo = true)
        pi.wifiConnect("wlan0", "Café: \"Zep\" \\net", null)

        expectProfiles()
        shell.expect("$N connection add type wifi ifname 'wlan0' con-name 'Open Playa' ssid 'Open Playa'", sudo = true, stdout = added("Open Playa"))
        shell.expect("$N --wait 45 connection up $fresh ifname 'wlan0'", sudo = true)
        pi.wifiConnect("wlan0", "Open Playa", "")

        expectProfiles()
        shell.expect("$N connection add type wifi ifname 'wlan0' con-name 'Gone' ssid 'Gone'", sudo = true, stdout = added("Gone"))
        shell.expect("$N --wait 45 connection up $fresh ifname 'wlan0'", sudo = true, stderr = "Error: Connection activation failed: No network with SSID 'Gone' found.\n", exit = 4)
        shell.expect("$N connection delete $fresh", sudo = true)
        val e = assertFailsWith<PiCommandException> { pi.wifiConnect("wlan0", "Gone", null) }
        assertEquals("Could not join “Gone”: that network is not in range.", e.message)
        shell.assertDone()
    }

    @Test
    fun `bad input never reaches the shell`() {
        assertFailsWith<PiCommandException> { pi.wifiConnect("wlan0; reboot", "x", null) }
        assertFailsWith<PiCommandException> { pi.wifiConnect("wlan0", "", null) }
        assertFailsWith<PiCommandException> { pi.wifiConnect("wlan0", "x".repeat(33), null) }
        assertFailsWith<PiCommandException> { pi.disconnect("../etc") }
        assertFailsWith<PiCommandException> { pi.deleteConnection("x; reboot") }
        assertFailsWith<PiCommandException> { pi.setIpv4(listOf("\$(reboot)"), Ipv4Config(Ipv4Method.AUTO)) }
        assertFailsWith<PiCommandException> { pi.setIpv4(listOf(net0), Ipv4Config(Ipv4Method.MANUAL, "192.168.1.300/24")) }
        assertFailsWith<PiCommandException> { pi.setIpv4(listOf(net0), Ipv4Config(Ipv4Method.MANUAL)) }
        assertFailsWith<PiCommandException> { pi.setIpv4(listOf(net0), Ipv4Config(Ipv4Method.AUTO, dns = listOf("dns.google"))) }
        assertFailsWith<PiCommandException> { pi.startAccessPoint(AccessPointConfig("wlan0", "Zep", "short")) }
        assertFailsWith<PiCommandException> { pi.startAccessPoint(AccessPointConfig("wlan0", "Zep", "longenough", channel = 36)) }
        assertFailsWith<PiCommandException> { pi.setPortal(PortalConfig("wlan0", 70000)) }
        assertFailsWith<PiCommandException> { pi.setPortal(PortalConfig("wlan0", 80, "no-slash")) }
        assertFailsWith<PiCommandException> { pi.setDhcpServer("wlan 0", null) }
        shell.assertDone()
    }

    @Test
    fun `disconnect, activate, deactivate and delete`() {
        shell.expect("$N device disconnect 'wlan0'", sudo = true)
        pi.disconnect("wlan0")
        shell.expect("$N device disconnect 'nosuch0'", sudo = true, stderr = fixture("1.42.4", "disconnect-unknown.err"), exit = 10)
        assertEquals(
            "Could not disconnect nosuch0: Device 'nosuch0' not found. not all devices found.",
            assertFailsWith<PiCommandException> { pi.disconnect("nosuch0") }.message,
        )
        shell.expect("$N --wait 45 connection up $net1", sudo = true)
        pi.setConnectionActive(net1, true)
        shell.expect("$N connection down $net1", sudo = true)
        pi.setConnectionActive(net1, false)
        shell.expect("$N connection delete $net1", sudo = true, stderr = fixture("1.52.0", "delete-unknown.err"), exit = 10)
        assertTrue("unknown connection" in assertFailsWith<PiCommandException> { pi.deleteConnection(net1) }.message!!)
        shell.assertDone()
    }

    // ----------------------------------------------------------------- IPv4

    @Test
    fun `IPv4 settings go to every profile, and the management link is restarted last and detached`() {
        expectProfiles()
        val set = "ipv4.method 'auto' ipv4.addresses '' ipv4.gateway '' ipv4.dns '9.9.9.9,1.1.1.1' ipv4.ignore-auto-dns 'yes'"
        shell.expect("$N connection modify $uplink $set", sudo = true)
        shell.expect("$N connection modify $net0 $set", sudo = true)
        shell.expect("$N connection modify $wifi $set", sudo = true)
        expectDevices()
        shell.expect("$N --wait 45 connection up $net0 ifname 'veth0'", sudo = true)
        shell.expect(
            "nohup sh -c 'sleep 2; $N --wait 45 connection up $uplink ifname '\\''mgmt0'\\''' >/dev/null 2>&1 </dev/null &",
            sudo = true,
        )
        // The Wi-Fi profile is not active, so there is nothing to restart for it.
        pi.setIpv4(listOf(uplink, net0, wifi), Ipv4Config(Ipv4Method.AUTO, dns = listOf("9.9.9.9", "1.1.1.1")))
        shell.assertDone()
    }

    @Test
    fun `each IPv4 method clears what it does not use`() {
        fun expectFor(config: Ipv4Config, settings: String) {
            expectProfiles()
            shell.expect("$N connection modify $wifi $settings", sudo = true)
            pi.setIpv4(listOf(wifi), config)
        }
        expectFor(
            Ipv4Config(Ipv4Method.MANUAL, "192.168.50.20/24", "192.168.50.1", listOf("192.168.50.1")),
            "ipv4.method 'manual' ipv4.addresses '192.168.50.20/24' ipv4.gateway '192.168.50.1' ipv4.dns '192.168.50.1' ipv4.ignore-auto-dns 'no'",
        )
        expectFor(
            Ipv4Config(Ipv4Method.SHARED, "192.168.50.1/24", gateway = "192.168.50.254"),
            "ipv4.method 'shared' ipv4.addresses '192.168.50.1/24' ipv4.gateway '' ipv4.dns '' ipv4.ignore-auto-dns 'no'",
        )
        expectFor(Ipv4Config(Ipv4Method.SHARED), "ipv4.method 'shared' ipv4.addresses '' ipv4.gateway '' ipv4.dns '' ipv4.ignore-auto-dns 'no'")
        expectFor(Ipv4Config(Ipv4Method.AUTO), "ipv4.method 'auto' ipv4.addresses '' ipv4.gateway '' ipv4.dns '' ipv4.ignore-auto-dns 'no'")
        expectFor(
            Ipv4Config(Ipv4Method.DISABLED, "10.0.0.1/8", "10.0.0.2", listOf("1.1.1.1")),
            "ipv4.method 'disabled' ipv4.addresses '' ipv4.gateway '' ipv4.dns '' ipv4.ignore-auto-dns 'no'",
        )
        expectFor(Ipv4Config(Ipv4Method.LINK_LOCAL), "ipv4.method 'link-local' ipv4.addresses '' ipv4.gateway '' ipv4.dns '' ipv4.ignore-auto-dns 'no'")
        shell.assertDone()
    }

    @Test
    fun `one profile failing does not stop the others, and is reported`() {
        expectProfiles()
        val set = "ipv4.method 'link-local' ipv4.addresses '' ipv4.gateway '' ipv4.dns '' ipv4.ignore-auto-dns 'no'"
        shell.expect("$N connection modify $net1 $set", sudo = true, stderr = "Error: Failed to modify connection 'it-net1': ipv4.method: something is off\n", exit = 1)
        shell.expect("$N connection modify $net0 $set", sudo = true)
        expectDevices()
        shell.expect("$N --wait 45 connection up $net0 ifname 'veth0'", sudo = true, stderr = "Error: Connection activation failed: IP configuration could not be reserved (no available address, timeout, etc.).\n", exit = 4)
        val e = assertFailsWith<PiCommandException> { pi.setIpv4(listOf(net1, net0, fresh), Ipv4Config(Ipv4Method.LINK_LOCAL)) }
        assertEquals(
            "Could not change “it-net1”: Failed to modify connection 'it-net1': ipv4.method: something is off. " +
                "A connection that was to be changed no longer exists. " +
                "“it-net0” was changed but did not start again: Connection activation failed: IP configuration could not be reserved (no available address, timeout, etc.).",
            e.message,
        )
        shell.assertDone()
    }

    @Test
    fun `a dropped connection is not dressed up as a refusal`() {
        expectProfiles()
        shell.expectThrowing(
            "$N connection modify $net0 ipv4.method 'auto' ipv4.addresses '' ipv4.gateway '' ipv4.dns '' ipv4.ignore-auto-dns 'no'",
            sudo = true, thrown = IOException("connection lost"),
        )
        val e = assertFailsWith<IOException> { pi.setIpv4(listOf(net0), Ipv4Config(Ipv4Method.AUTO)) }
        assertTrue(e !is PiCommandException)
    }

    // --------------------------------------------------------- access point

    private val apShow = "$N -s -t -f ${NmPiNetwork.AP_FIELDS} connection show $ap"
    private val wpa2 = "$SEC.key-mgmt 'wpa-psk' $SEC.proto 'rsn' $SEC.pairwise 'ccmp' $SEC.group 'ccmp' $SEC.pmf 'disable'"

    @ParameterizedTest
    @ValueSource(strings = ["1.42.4", "1.52.0"])
    fun `the access point is read back with its password`(version: String) {
        shell.expect(NmPiNetwork.PROFILES_COMMAND, stdout = fixture("1.42.4", "profiles.txt"))
        shell.expect(apShow, sudo = true, stdout = fixture(version, "ap.txt"))
        assertEquals(
            AccessPointConfig("wlan0", "Zep Car: 1", "desert: dust\\1", WifiBand.BAND_5GHZ, 44, hidden = true, address = "192.168.50.1/24"),
            pi.accessPoint("wlan0"),
        )
        shell.expect(NmPiNetwork.PROFILES_COMMAND, stdout = fixture("1.42.4", "profiles.txt"))
        assertNull(pi.accessPoint("wlan1"))
        shell.assertDone()
    }

    @Test
    fun `a new access point is made WPA2-only, and its password goes in on stdin`() {
        shell.expect(NmPiNetwork.PROFILES_COMMAND, stdout = "")
        shell.expect(
            "$N connection add type wifi ifname 'wlan0' con-name 'pinet-ap-wlan0' ssid 'Zep'\\''s Car' " +
                "connection.autoconnect 'yes' connection.autoconnect-priority '10' 802-11-wireless.mode 'ap' 802-11-wireless.band 'bg' " +
                "802-11-wireless.channel '6' 802-11-wireless.hidden 'no' ipv4.method 'shared' ipv4.addresses '192.168.50.1/24' ipv4.gateway '' " +
                "$wpa2 ipv6.method disabled",
            sudo = true, stdout = fixture("1.42.4", "add.txt"),
        )
        shell.expect("$N --wait 45 connection up $ap ifname 'wlan0' passwd-file /dev/stdin", sudo = true, stdin = "$SEC.psk:desert dust\n")
        shell.expect("$N -s -t -f $SEC.psk connection show $ap", sudo = true, stdout = "$SEC.psk:desert dust\n")
        pi.startAccessPoint(AccessPointConfig("wlan0", "Zep's Car", "desert dust", channel = 6, address = "192.168.50.1/24"))
        shell.assertDone()
    }

    @Test
    fun `an access point whose password stays is updated in place`() {
        expectProfiles()
        shell.expect(apShow, sudo = true, stdout = fixture("1.42.4", "ap.txt"))
        shell.expect(
            "$N connection modify $ap connection.autoconnect 'no' connection.autoconnect-priority '0' 802-11-wireless.mode 'ap' " +
                "802-11-wireless.band 'bg' 802-11-wireless.channel '' 802-11-wireless.hidden 'no' ipv4.method 'shared' ipv4.addresses '' " +
                "ipv4.gateway '' $wpa2 802-11-wireless.ssid 'Renamed'",
            sudo = true,
        )
        shell.expect("$N --wait 45 connection up $ap ifname 'wlan0'", sudo = true)
        pi.startAccessPoint(AccessPointConfig("wlan0", "Renamed", "desert: dust\\1", autoconnect = false))
        shell.assertDone()
    }

    @Test
    fun `a changed password means a fresh profile`() {
        expectProfiles()
        shell.expect(apShow, sudo = true, stdout = fixture("1.42.4", "ap.txt"))
        shell.expect("$N connection delete $ap", sudo = true)
        shell.expect(
            "$N connection add type wifi ifname 'wlan0' con-name 'pinet-ap-wlan0' ssid 'Zep' " +
                "connection.autoconnect 'yes' connection.autoconnect-priority '10' 802-11-wireless.mode 'ap' 802-11-wireless.band 'a' " +
                "802-11-wireless.channel '' 802-11-wireless.hidden 'yes' ipv4.method 'shared' ipv4.addresses '' ipv4.gateway '' " +
                "$wpa2 ipv6.method disabled",
            sudo = true, stdout = added("pinet-ap-wlan0"),
        )
        shell.expect(
            "$N --wait 45 connection up $fresh ifname 'wlan0' passwd-file /dev/stdin", sudo = true, stdin = "$SEC.psk:new password\n",
            stderr = "Error: Connection activation failed: 802.1X supplicant took too long to authenticate\n", exit = 4,
        )
        val e = assertFailsWith<PiCommandException> {
            pi.startAccessPoint(AccessPointConfig("wlan0", "Zep", "new password", WifiBand.BAND_5GHZ, hidden = true))
        }
        assertEquals("Could not start the access point: Connection activation failed: 802.1X supplicant took too long to authenticate.", e.message)
        shell.assertDone()
    }

    @Test
    fun `an open access point drops the security settings`() {
        expectProfiles()
        shell.expect(apShow, sudo = true, stdout = fixture("1.42.4", "ap.txt"))
        shell.expect(
            "$N connection modify $ap connection.autoconnect 'yes' connection.autoconnect-priority '10' 802-11-wireless.mode 'ap' " +
                "802-11-wireless.band 'bg' 802-11-wireless.channel '11' 802-11-wireless.hidden 'no' ipv4.method 'shared' ipv4.addresses '' " +
                "ipv4.gateway '' 802-11-wireless.ssid 'Open Car' remove $SEC",
            sudo = true,
        )
        shell.expect("$N --wait 45 connection up $ap ifname 'wlan0'", sudo = true)
        pi.startAccessPoint(AccessPointConfig("wlan0", "Open Car", null, channel = 11))
        shell.assertDone()
    }

    @Test
    fun `stopping an access point`() {
        // Not running: nothing to stop.
        expectProfiles()
        shell.expect(apShow, sudo = true, stdout = fixture("1.42.4", "ap.txt"))
        pi.stopAccessPoint("wlan0")

        val running = fixture("1.42.4", "profiles.txt").trimEnd().removeSuffix("==") + "GENERAL.DEVICES:wlan0\nGENERAL.STATE:activated\n==\n"
        shell.expect(NmPiNetwork.PROFILES_COMMAND, stdout = running)
        shell.expect(apShow, sudo = true, stdout = fixture("1.42.4", "ap.txt"))
        shell.expect("$N connection down $ap", sudo = true)
        pi.stopAccessPoint("wlan0")

        expectProfiles()
        shell.expect(apShow, sudo = true, stdout = fixture("1.42.4", "ap.txt"))
        shell.expect("$N connection delete $ap", sudo = true)
        pi.stopAccessPoint("wlan0", forget = true)

        shell.expect(NmPiNetwork.PROFILES_COMMAND, stdout = "")
        pi.stopAccessPoint("wlan0", forget = true)
        shell.assertDone()
    }

    // ---------------------------------------------------------- DHCP server

    private val dhcpDir = "/etc/NetworkManager/dnsmasq-shared.d"
    private val dhcpFile = "$dhcpDir/pinet-dhcp-veth0.conf"
    private val dhcpTest = "dnsmasq --test --conf-file=/dev/null --conf-dir=$dhcpDir"
    private fun write(path: String, mode: String = "644"): String {
        val dir = path.substringBeforeLast('/')
        return "mkdir -p $dir && cat > $dir/.pinet-tmp && chmod $mode $dir/.pinet-tmp && mv -f $dir/.pinet-tmp $path"
    }

    private val veth0Settings = DhcpServerConfig("10.77.0.100", "10.77.0.120", "12h", listOf("1.1.1.1", "9.9.9.9"), "camp.lan")
    private val veth0File = """
        |# Managed by the PiNet app: DHCP server settings for veth0. Changes made here are overwritten.
        |dhcp-range=tag:veth0,10.77.0.100,10.77.0.120
        |dhcp-host=*:*:*:*:*:*,tag:veth0,12h
        |dhcp-option=tag:veth0,option:dns-server,1.1.1.1,9.9.9.9
        |dhcp-option=tag:veth0,option:domain-name,camp.lan
        |dhcp-option=tag:veth0,option:domain-search,camp.lan
        |""".trimMargin()

    @Test
    fun `DHCP settings are written, checked by dnsmasq, and the shared network restarted`() {
        expectDevices()
        shell.expect("cat $dhcpFile 2>/dev/null", exit = 1)
        shell.expect(write(dhcpFile), sudo = true, stdin = veth0File)
        shell.expect(dhcpTest, sudo = true, stderr = "dnsmasq: syntax check OK.\n")
        expectProfiles()
        // NetworkManager 1.42 has no range property of its own to keep in step.
        shell.expect("$N -g ipv4.shared-dhcp-range connection show $net0", stderr = fixture("1.42.4", "native-range.txt").substringAfter('\n'), exit = 2)
        expectDevices()
        shell.expect("$N --wait 45 connection up $net0 ifname 'veth0'", sudo = true)
        pi.setDhcpServer("veth0", veth0Settings)
        shell.assertDone()
    }

    @Test
    fun `NetworkManager's own range follows ours where it has one`() {
        expectDevices()
        shell.expect("cat $dhcpFile 2>/dev/null", stdout = veth0File)
        val changed = veth0File.replace("10.77.0.120", "10.77.0.150")
        shell.expect(write(dhcpFile), sudo = true, stdin = changed)
        shell.expect(dhcpTest, sudo = true)
        expectProfiles()
        shell.expect("$N -g ipv4.shared-dhcp-range connection show $net0", stdout = "10.77.0.100,10.77.0.120\n")
        shell.expect("$N connection modify $net0 ipv4.shared-dhcp-range '10.77.0.100,10.77.0.150'", sudo = true)
        expectDevices()
        shell.expect("$N --wait 45 connection up $net0 ifname 'veth0'", sudo = true)
        pi.setDhcpServer("veth0", veth0Settings.copy(rangeEnd = "10.77.0.150"))

        // Removing the settings clears the range we set there…
        shell.expect("cat $dhcpFile 2>/dev/null", stdout = changed)
        shell.expect("rm -f $dhcpFile", sudo = true)
        expectProfiles()
        shell.expect("$N -g ipv4.shared-dhcp-range connection show $net0", stdout = "10.77.0.100,10.77.0.150\n")
        shell.expect("$N connection modify $net0 ipv4.shared-dhcp-range ''", sudo = true)
        expectDevices()
        shell.expect("$N --wait 45 connection up $net0 ifname 'veth0'", sudo = true)
        pi.setDhcpServer("veth0", null)

        // …but not one somebody else put there.
        shell.expect("cat $dhcpFile 2>/dev/null", stdout = veth0File)
        shell.expect("rm -f $dhcpFile", sudo = true)
        expectProfiles()
        shell.expect("$N -g ipv4.shared-dhcp-range connection show $net0", stdout = "10.77.0.50,10.77.0.60\n")
        expectDevices()
        shell.expect("$N --wait 45 connection up $net0 ifname 'veth0'", sudo = true)
        pi.setDhcpServer("veth0", DhcpServerConfig())
        shell.assertDone()
    }

    @Test
    fun `a file dnsmasq rejects is taken back`() {
        val defaults = "$dhcpDir/pinet-dhcp.conf"
        val old = "# old\ndhcp-option=option:dns-server,8.8.8.8\n"
        shell.expect("cat $defaults 2>/dev/null", stdout = old)
        shell.expect(
            write(defaults), sudo = true,
            stdin = "# Managed by the PiNet app: DHCP server settings for every shared network. Changes made here are overwritten.\n" +
                "dhcp-host=*:*:*:*:*:*,45m\n",
        )
        shell.expect(dhcpTest, sudo = true, stderr = "\ndnsmasq: bad option at line 3 of $dhcpDir/other.conf\n", exit = 1)
        shell.expect(write(defaults), sudo = true, stdin = old)
        val e = assertFailsWith<PiCommandException> { pi.setDhcpServer(null, DhcpServerConfig(leaseTime = "45m")) }
        assertEquals(
            "Could not change the DHCP settings: dnsmasq does not accept them (dnsmasq: bad option at line 3 of $dhcpDir/other.conf).",
            e.message,
        )
        shell.assertDone()
    }

    @Test
    fun `defaults restart every shared network, and removing what is not there does nothing`() {
        val defaults = "$dhcpDir/pinet-dhcp.conf"
        shell.expect("cat $defaults 2>/dev/null", exit = 1)
        pi.setDhcpServer(null, null)

        shell.expect("cat $defaults 2>/dev/null", stdout = "dhcp-host=*:*:*:*:*:*,45m\n")
        shell.expect("rm -f $defaults", sudo = true)
        expectProfiles()
        expectDevices()
        shell.expect("$N --wait 45 connection up $net0 ifname 'veth0'", sudo = true)
        pi.setDhcpServer(null, null)
        shell.assertDone()
    }

    @Test
    fun `DHCP settings are read back from the files`() {
        shell.expect("cat $dhcpFile 2>/dev/null", stdout = veth0File)
        assertEquals(veth0Settings, pi.dhcpServer("veth0"))
        shell.expect("cat $dhcpDir/pinet-dhcp.conf 2>/dev/null", exit = 1)
        assertNull(pi.dhcpServer(null))
        shell.expect("cat $dhcpDir/pinet-dhcp.conf 2>/dev/null", stdout = "# nothing left\n")
        assertNull(pi.dhcpServer(null))
        shell.assertDone()
    }

    @ParameterizedTest
    @ValueSource(strings = ["1.42.4", "1.52.0"])
    fun `leases are read from NetworkManager's dnsmasq files`(version: String) {
        shell.expect(NmPiNetwork.LEASES_COMMAND, sudo = true, stdout = fixture(version, "leases.txt"))
        val leases = pi.leases()
        assertEquals(setOf("veth0", "veth1"), leases.map { it.device }.toSet())
        assertTrue(leases.size >= 6)
        assertTrue(leases.all { it.ip.startsWith("10.77.0.") || it.ip.startsWith("192.168.78.") })
        assertTrue(leases.all { it.mac.length == 17 && it.hostname == null && it.expiresAtEpochSec > 1_796_000_000 })
    }

    // ------------------------------------------------------- captive portal

    private val tools = "PATH=\"\$PATH:/usr/sbin:/sbin\"; command -v nft; command -v python3; command -v systemctl; true"
    private val start = "systemctl daemon-reload && systemctl enable -q pinet-portal.service && " +
        "systemctl restart pinet-portal.service && sleep 1 && systemctl is-active -q pinet-portal.service"
    private val uninstall = "systemctl disable -q --now pinet-portal.service 2>/dev/null; " +
        "PATH=\"\$PATH:/usr/sbin:/sbin\" nft delete table ip pinet_portal 2>/dev/null; " +
        "rm -f /etc/systemd/system/pinet-portal.service /usr/local/lib/pinet/portal-redirect.py /etc/pinet/portal/pinet-portal.nft && " +
        "{ rmdir /etc/pinet/portal /etc/pinet /usr/local/lib/pinet 2>/dev/null; systemctl daemon-reload; true; }"
    private val veth0Portal = PortalFiles.Entry(PortalConfig("veth0", 8080, "/hello?a=b"), 47080, 47053)

    private fun expectInstall(entry: PortalFiles.Entry, all: List<PortalFiles.Entry>) {
        shell.expect(write(PortalFiles.SCRIPT_PATH, "755"), sudo = true, stdin = PORTAL_REDIRECT_PY)
        shell.expect(write(PortalFiles.confPath(entry.config.device)), sudo = true, stdin = PortalFiles.renderConf(entry))
        shell.expect(write(PortalFiles.RULES_PATH), sudo = true, stdin = PortalFiles.renderRules(all))
        shell.expect(write(PortalFiles.UNIT_PATH), sudo = true, stdin = PortalFiles.renderUnit("/usr/sbin/nft", "/usr/bin/python3"))
    }

    @Test
    fun `a portal installs its files and starts the service`() {
        expectProfiles()
        shell.expect(tools, sudo = true, stdout = "/usr/sbin/nft\n/usr/bin/python3\n/usr/bin/systemctl\n")
        shell.expect(PortalFiles.LIST_COMMAND, stdout = "")
        expectInstall(veth0Portal, listOf(veth0Portal))
        shell.expect("/usr/sbin/nft -c -f /etc/pinet/portal/pinet-portal.nft", sudo = true)
        shell.expect(start, sudo = true)
        pi.setPortal(veth0Portal.config)
        shell.assertDone()
    }

    @Test
    fun `a portal needs a shared network and its tools`() {
        expectProfiles()
        val notShared = assertFailsWith<PiCommandException> { pi.setPortal(PortalConfig("veth1", 8080)) }
        assertTrue(notShared.message!!.startsWith("veth1 is not serving a shared network."))

        expectProfiles()
        shell.expect(tools, sudo = true, stdout = "/usr/bin/python3\n/usr/bin/systemctl\n")
        val noNft = assertFailsWith<PiCommandException> { pi.setPortal(veth0Portal.config) }
        assertEquals("Could not set up the portal: the Pi has no nft. Install it with “sudo apt install nftables”.", noNft.message)
        shell.assertDone()
    }

    @Test
    fun `a portal whose service will not start is taken out again`() {
        expectProfiles()
        shell.expect(tools, sudo = true, stdout = "/usr/sbin/nft\n/usr/bin/python3\n/usr/bin/systemctl\n")
        shell.expect(PortalFiles.LIST_COMMAND, stdout = "")
        expectInstall(veth0Portal, listOf(veth0Portal))
        shell.expect("/usr/sbin/nft -c -f /etc/pinet/portal/pinet-portal.nft", sudo = true)
        shell.expect(start, sudo = true, stderr = "Job for pinet-portal.service failed because the control process exited with error code.\n", exit = 1)
        shell.expect("rm -f /etc/pinet/portal/veth0.conf", sudo = true)
        shell.expect(PortalFiles.LIST_COMMAND, stdout = "")
        shell.expect(uninstall, sudo = true)
        val e = assertFailsWith<PiCommandException> { pi.setPortal(veth0Portal.config) }
        assertTrue(e.message!!.startsWith("Could not set up the portal: its service did not start: Job for pinet-portal.service failed"))
        shell.assertDone()
    }

    @Test
    fun `portals are listed, and removing one keeps the other running`() {
        val other = PortalFiles.Entry(PortalConfig("wlan0", 80, "/", catchAllDns = false), 47081, null)
        val both = "#file /etc/pinet/portal/veth0.conf\n${PortalFiles.renderConf(veth0Portal)}#file /etc/pinet/portal/wlan0.conf\n${PortalFiles.renderConf(other)}"
        shell.expect(PortalFiles.LIST_COMMAND, stdout = both)
        assertEquals(listOf(veth0Portal.config, other.config), pi.portals())

        shell.expect("rm -f /etc/pinet/portal/veth0.conf", sudo = true)
        shell.expect(PortalFiles.LIST_COMMAND, stdout = "#file /etc/pinet/portal/wlan0.conf\n${PortalFiles.renderConf(other)}")
        shell.expect(write(PortalFiles.RULES_PATH), sudo = true, stdin = PortalFiles.renderRules(listOf(other)))
        shell.expect("systemctl restart pinet-portal.service", sudo = true)
        pi.removePortal("veth0")

        shell.expect("rm -f /etc/pinet/portal/wlan0.conf", sudo = true)
        shell.expect(PortalFiles.LIST_COMMAND, stdout = "")
        shell.expect(uninstall, sudo = true)
        pi.removePortal("wlan0")
        shell.assertDone()
    }

    private companion object {
        const val N = "LC_ALL=C.UTF-8 nmcli"
        const val SEC = "802-11-wireless-security"
    }
}
