package com.zepdriver.pinet.core

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs [NmPiNetwork] against a real NetworkManager, with real DHCP clients
 * and web requests coming from a second network namespace. Off unless
 * PINET_IT=1, because it needs root and the sandbox that
 * `src/test/resources/it/pinet-it-env.sh up [ROOT]` builds:
 *
 *     sudo sh pinet-core/src/test/resources/it/pinet-it-env.sh up /srv/bookworm
 *     sudo PINET_IT=1 PINET_IT_ROOT=/srv/bookworm gradle :pinet-core:test --tests '*IntegrationTest'
 *
 * By default [NmPiNetwork] gets a local root shell. To put the real SSH client,
 * a password login and sudo in between, as in the app, bring the sandbox up
 * with PINET_IT_SSH_USER and PINET_IT_SSH_PASSWORD set and add
 * PINET_IT_SSH=user:password@172.31.98.2 to the test run.
 *
 * ROOT is a root filesystem holding the NetworkManager to test (a debootstrap
 * chroot, or / for the host's own).
 *
 * There is no Wi-Fi radio in such a sandbox, so for Wi-Fi and the access
 * point only the creation of profiles is covered: NetworkManager checks every
 * property name and value there, and activation then fails for want of a
 * device.
 */
@EnabledIfEnvironmentVariable(named = "PINET_IT", matches = "1")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class NmPiNetworkIntegrationTest {
    private val root = System.getenv("PINET_IT_ROOT") ?: "/"
    private val onPi = listOf("ip", "netns", "exec", "pi") + if (root == "/") emptyList() else listOf("chroot", root)

    /** Root on the Pi, for setting the scene and looking at the result behind [pi]'s back. */
    private val admin = LocalShell(onPi, mapOf("SSH_CONNECTION" to "172.31.99.1 50000 172.31.99.2 22"))

    // user:password@host[:port], to drive the Pi the way the app does: over a real SSH login, with sudo.
    private val ssh: SshTarget? = System.getenv("PINET_IT_SSH")?.takeIf { it.isNotEmpty() }?.let {
        val host = it.substringAfterLast('@')
        val login = it.substringBeforeLast('@')
        SshTarget(host.substringBefore(':'), host.substringAfter(':', "22").toInt(), login.substringBefore(':'), login.substringAfter(':'))
    }

    private fun connect(target: SshTarget): Shell = JschSshConnector().connect(target, { true })

    // Without SSH the tests pretend to have logged in from 172.31.99.1 to the Pi's mgmt0 address.
    private var shell: Shell = ssh?.let { connect(it) } ?: admin
    private var pi = NmPiNetwork(shell)
    private val managementDevice = if (ssh == null) "mgmt0" else "ssh0"
    private val managementProfile = if (ssh == null) "uplink" else "sshlink"
    private val managementNet = if (ssh == null) "172.31.99" else "172.31.98"
    private val client = LocalShell(listOf("ip", "netns", "exec", "cl"))
    private val udhcpcScript = File(javaClass.getResource("/it/udhcpc-print.sh")!!.toURI()).also { it.setExecutable(true) }
    // A different set of client MAC addresses on every run: dnsmasq remembers the ones it has served.
    private val macPrefix = "02:%02x:%02x:%02x:00".format(*Array(3) { (0..255).random() })
    private var macCounter = 0x10

    private fun sh(command: String): String {
        val r = admin.exec(command)
        assertTrue(r.ok, "failed: $command\n${r.stderr}")
        return r.stdout
    }

    private fun uuidOf(name: String): String = pi.connections().first { it.name == name }.uuid

    /**
     * Asks for a lease on the client end [iface] as a device never seen
     * before (dnsmasq gives a returning one its old address back) and returns
     * what the server offered.
     */
    private fun lease(iface: String): Map<String, String> {
        client.exec("ip link set $iface down; ip link set $iface address $macPrefix:${"%02x".format(macCounter++)}; ip link set $iface up")
        Thread.sleep(300)
        val r = client.exec("busybox udhcpc -i $iface -n -q -f -t 6 -T 1 -s ${udhcpcScript.absolutePath} 2>&1", timeoutMs = 20_000)
        val line = r.stdout.lines().firstOrNull { it.startsWith("ip=") } ?: error("no lease on $iface:\n${r.stdout}")
        // "ip=… mask=… router=… dns=a b domain=… search=… lease=…"
        return Regex("(\\w+)=(.*?)(?= \\w+=|$)").findAll(line).associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun curl(args: String): String = client.exec("curl --noproxy '*' -s -m 5 $args", timeoutMs = 10_000).stdout

    private fun host(address: String): Int = address.substringAfterLast('.').toInt()

    @BeforeAll
    fun createProfiles() {
        for (name in listOf("it-net0", "it-net1", "pinet-ap-wlan9", "it wifi: \"café\"", "Other AP")) {
            admin.exec("nmcli connection delete ${shQuote(name)}")
        }
        pi.portals().forEach { pi.removePortal(it.device) }
        pi.setDhcpServer(null, null)
        pi.setDhcpServer("veth0", null)
        admin.exec("rm -f /var/lib/NetworkManager/dnsmasq-veth*.leases")
        sh("nmcli connection add type ethernet ifname veth0 con-name it-net0 ipv4.method disabled ipv6.method disabled")
        sh("nmcli connection add type ethernet ifname veth1 con-name it-net1 ipv4.method disabled ipv6.method disabled")
        sh("nmcli connection up it-net0 && nmcli connection up it-net1")
    }

    @AfterAll
    fun cleanUp() {
        admin.exec("pkill -f 'http.server 80'")
        pi.portals().forEach { pi.removePortal(it.device) }
        pi.setDhcpServer(null, null)
        pi.setDhcpServer("veth0", null)
        admin.exec("nmcli connection delete it-net0 it-net1")
        if (shell !== admin) shell.close()
    }

    @Test @Order(1)
    fun probeAndDevices() {
        val info = pi.probe()
        println("probe: $info")
        assertNotNull(info.networkManagerVersion)
        assertTrue(info.sudoWorks)
        assertEquals(managementDevice, info.managementDevice)
        assertTrue(info.hostname.isNotEmpty() && info.os.isNotEmpty())

        val devices = pi.devices().associateBy { it.name }
        assertEquals(DeviceType.ETHERNET, devices.getValue("veth0").type)
        assertEquals("connected", devices.getValue("mgmt0").state)
        assertEquals(listOf("172.31.99.2/24"), devices.getValue("mgmt0").ipv4)
        assertEquals(listOf(managementDevice), devices.values.filter { it.isManagementLink }.map { it.name })
        assertFalse(devices.getValue("veth0").isManagementLink)
        assertEquals("it-net0", devices.getValue("veth0").connection)
        assertEquals(uuidOf("it-net0"), devices.getValue("veth0").connectionUuid)
        assertTrue(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}").matches(devices.getValue("veth0").mac!!))
        assertEquals(DeviceType.LOOPBACK, devices.getValue("lo").type)
    }

    @Test @Order(2)
    fun sharedNetworkServesDhcp() {
        pi.setIpv4(listOf(uuidOf("it-net0"), uuidOf("it-net1")), Ipv4Config(Ipv4Method.SHARED))
        // NetworkManager picks 10.42.x.1/24 for each.
        val picked = pi.devices().filter { it.name.startsWith("veth") }.flatMap { it.ipv4 }
        assertEquals(2, picked.size)
        assertTrue(picked.all { it.startsWith("10.42.") })

        pi.setIpv4(listOf(uuidOf("it-net0")), Ipv4Config(Ipv4Method.SHARED, address = "10.77.0.1/24"))
        pi.setIpv4(listOf(uuidOf("it-net1")), Ipv4Config(Ipv4Method.SHARED, address = "192.168.78.1/24"))
        val net0 = pi.connections().first { it.name == "it-net0" }
        assertEquals(Ipv4Config(Ipv4Method.SHARED, address = "10.77.0.1/24"), net0.ipv4)
        assertTrue(net0.active)
        assertEquals("veth0", net0.device)
        assertEquals(listOf("10.77.0.1/24"), pi.devices().first { it.name == "veth0" }.ipv4)

        val offer = lease("c0")
        assertTrue(offer.getValue("ip").startsWith("10.77.0."))
        assertEquals("10.77.0.1", offer["router"])
        assertEquals("10.77.0.1", offer["dns"])
        assertEquals("3600", offer["lease"])
        assertNull(pi.dhcpServer("veth0"))
        assertNull(pi.dhcpServer(null))
    }

    @Test @Order(3)
    fun dhcpSettingsPerDeviceAndDefaults() {
        val forVeth0 = DhcpServerConfig("10.77.0.100", "10.77.0.120", "2h", listOf("1.1.1.1", "9.9.9.9"), "camp.lan")
        pi.setDhcpServer("veth0", forVeth0)
        assertEquals(forVeth0, pi.dhcpServer("veth0"))
        repeat(3) {
            val offer = lease("c0")
            assertTrue(host(offer.getValue("ip")) in 100..120, "outside the range: $offer")
            assertEquals("7200", offer["lease"])
            assertEquals("1.1.1.1 9.9.9.9", offer["dns"])
            assertEquals("camp.lan", offer["domain"])
        }
        // The other network is untouched…
        assertEquals("3600", lease("c1")["lease"])

        // …until defaults are set, which the per-device settings still beat.
        val defaults = DhcpServerConfig(leaseTime = "45m", dnsServers = listOf("8.8.8.8"), domain = "global.lan")
        pi.setDhcpServer(null, defaults)
        assertEquals(defaults, pi.dhcpServer(null))
        val other = lease("c1")
        assertEquals("2700", other["lease"])
        assertEquals("8.8.8.8", other["dns"])
        assertEquals("global.lan", other["domain"])
        assertTrue(other.getValue("ip").startsWith("192.168.78."))
        val mine = lease("c0")
        assertEquals("7200", mine["lease"])
        assertEquals("1.1.1.1 9.9.9.9", mine["dns"])
        assertEquals("camp.lan", mine["domain"])

        val leases = pi.leases()
        assertTrue(leases.any { it.device == "veth0" && it.ip == mine["ip"] && it.mac.startsWith(macPrefix) })
        assertTrue(leases.any { it.device == "veth1" && it.ip == other["ip"] })
        assertTrue(leases.all { it.expiresAtEpochSec > System.currentTimeMillis() / 1000 })

        // Only part of the settings given per device: the rest falls back to the defaults.
        pi.setDhcpServer("veth0", DhcpServerConfig(leaseTime = "infinite"))
        val mixed = lease("c0")
        assertEquals("8.8.8.8", mixed["dns"])
        assertEquals("4294967295", mixed["lease"])
        assertEquals(0L, pi.leases().first { it.ip == mixed["ip"] }.expiresAtEpochSec)

        assertFailsWith<PiCommandException> { pi.setDhcpServer(null, DhcpServerConfig("10.77.0.100", "10.77.0.120")) }
        assertFailsWith<PiCommandException> { pi.setDhcpServer("veth0", DhcpServerConfig("10.99.0.100", "10.99.0.120")) }

        pi.setDhcpServer("veth0", null)
        assertNull(pi.dhcpServer("veth0"))
        assertEquals("2700", lease("c0")["lease"])
        pi.setDhcpServer(null, null)
        assertNull(pi.dhcpServer(null))
        val plain = lease("c0")
        assertEquals("3600", plain["lease"])
        assertEquals("10.77.0.1", plain["dns"])
    }

    @Test @Order(4)
    fun rangeIsExclusiveWhereNetworkManagerSupportsIt() {
        // Forget earlier clients, or the four addresses may already be spoken for.
        sh("nmcli connection down it-net0 && rm -f /var/lib/NetworkManager/dnsmasq-veth0.leases && nmcli connection up it-net0")
        pi.setDhcpServer("veth0", DhcpServerConfig("10.77.0.200", "10.77.0.203"))
        val dnsmasq = sh("ps -eo args | grep '^/usr/sbin/dnsmasq.*listen-address=10.77.0.1'")
        val native = admin.exec("nmcli -g ipv4.shared-dhcp-range connection show it-net0")
        if (native.ok) {
            assertEquals("10.77.0.200,10.77.0.203", native.stdout.trim())
            assertContains(dnsmasq, "--dhcp-range=10.77.0.200,10.77.0.203,")
        } else {
            assertContains(dnsmasq, "--dhcp-range=10.77.0.10,10.77.0.254,")
        }
        val got = (1..3).map { host(lease("c0").getValue("ip")) }
        assertTrue(got.all { it in 200..203 } && got.toSet().size == 3, "outside the range: $got")
        pi.setDhcpServer("veth0", null)
        if (native.ok) assertEquals("", sh("nmcli -g ipv4.shared-dhcp-range connection show it-net0").trim())
    }

    @Test @Order(5)
    fun captivePortal() {
        val www = File(root, "tmp/pinet-it-www").apply { mkdirs() }
        File(www, "index.html").writeText("hello from the app\n")
        val inRoot = "/tmp/pinet-it-www"
        admin.exec("cd $inRoot && setsid python3 -m http.server 8080 >/dev/null 2>&1 </dev/null &")
        admin.exec("cd $inRoot && setsid python3 -m http.server 80 --bind 192.168.78.1 >/dev/null 2>&1 </dev/null &")

        assertFailsWith<PiCommandException> { pi.setPortal(PortalConfig("mgmt0", 8080)) }
        assertEquals(emptyList(), pi.portals())

        // App on a port of its own, every name resolving to the portal.
        val first = PortalConfig("veth0", 8080, "/index.html?from=portal&n=a b")
        pi.setPortal(first)
        assertEquals(listOf(first), pi.portals())
        lease("c0")
        client.exec("ip route replace default via 10.77.0.1 dev c0")
        assertEquals("192.0.2.1", client.exec("dig +short +tries=1 +time=2 @10.77.0.1 connectivitycheck.gstatic.com").stdout.trim())
        // A phone with a DNS server of its own choosing is caught as well.
        assertEquals("192.0.2.1", client.exec("dig +short +tries=1 +time=2 @8.8.8.8 captive.apple.com").stdout.trim())
        val wanted = "http://10.77.0.1:8080/index.html?from=portal&n=a%20b"
        for (probe in listOf(
            "connectivitycheck.gstatic.com/generate_204", "captive.apple.com/hotspot-detect.html",
            "www.msftconnecttest.com/connecttest.txt", "detectportal.firefox.com/canonical.html",
        )) {
            val name = probe.substringBefore('/')
            val answer = curl("-i --resolve $name:80:192.0.2.1 http://$probe")
            assertTrue(answer.startsWith("HTTP/1.0 302"), answer)
            assertContains(answer, "Location: $wanted\r\n")
            assertEquals("hello from the app\n", curl("-L --resolve $name:80:192.0.2.1 http://$probe"))
        }
        // Port 80 on the Pi itself leads to the app too, and HTTPS fails at once.
        assertEquals(wanted, curl("-o /dev/null -w '%{redirect_url}' http://10.77.0.1/whatever"))
        val https = client.exec("curl --noproxy '*' -sk -m 5 -o /dev/null -w '%{time_total}' https://192.0.2.1/")
        assertTrue(https.exitCode == 7 && https.stdout.toDouble() < 1.0, "https: $https")

        // A second network whose app is on port 80, without catch-all DNS.
        val second = PortalConfig("veth1", 80, "/", catchAllDns = false)
        pi.setPortal(second)
        assertEquals(listOf(first, second), pi.portals())
        lease("c1")
        client.exec("ip route replace default via 192.168.78.1 dev c1")
        assertEquals("hello from the app\n", curl("http://192.168.78.1/index.html"))
        val elsewhere = curl("-i http://203.0.113.9/generate_204")
        assertTrue(elsewhere.startsWith("HTTP/1.0 302"), elsewhere)
        assertContains(elsewhere, "Location: http://192.168.78.1/\r\n")
        assertFalse("192.0.2.1" in client.exec("dig +short +tries=1 +time=1 @192.168.78.1 example.com").stdout)
        // The first portal still works next to it.
        client.exec("ip route replace default via 10.77.0.1 dev c0")
        assertEquals(wanted, curl("-o /dev/null -w '%{redirect_url}' http://198.51.100.7/"))

        // NetworkManager's own rules for the shared networks are still there.
        val rules = sh("nft list ruleset; iptables-save 2>/dev/null; true")
        assertContains(rules, "pinet_portal")
        assertTrue("nm-shared-veth0" in rules, "NetworkManager's rules are gone:\n$rules")

        // Changing a portal keeps its place; removing one leaves the other running.
        val moved = first.copy(path = "/index.html")
        pi.setPortal(moved)
        assertEquals("http://10.77.0.1:8080/index.html", curl("-o /dev/null -w '%{redirect_url}' http://198.51.100.7/"))
        pi.removePortal("veth0")
        assertEquals(listOf(second), pi.portals())
        assertEquals("", curl("-o /dev/null -w '%{redirect_url}' http://10.77.0.1/whatever"))
        client.exec("ip route replace default via 192.168.78.1 dev c1")
        assertContains(curl("-i http://203.0.113.9/"), "Location: http://192.168.78.1/\r\n")

        pi.removePortal("veth1")
        assertEquals(emptyList(), pi.portals())
        assertFalse("pinet_portal" in sh("nft list ruleset"))
        assertFalse(admin.exec("ls /etc/pinet /usr/local/lib/pinet /etc/systemd/system/pinet-portal.service").ok)
        assertFalse(admin.exec("pgrep -f portal-redirect.py").ok)
        client.exec("ip route del default")
        admin.exec("pkill -f 'http.server 80'")
    }

    @Test @Order(6)
    fun wifiAndAccessPointProfilesAreAcceptedByNetworkManager() {
        // No radio: activation must fail, and a failed join must leave no profile behind.
        val ssid = "it wifi: \"café\""
        val failed = assertFailsWith<PiCommandException> { pi.wifiConnect("wlan9", ssid, "correct horse", hidden = true) }
        println("wifiConnect without a radio: ${failed.message}")
        assertFalse("property" in failed.message!!, "NetworkManager refused a property: ${failed.message}")
        assertTrue(pi.connections().none { it.ssid == ssid })
        assertFailsWith<PiCommandException> { pi.wifiConnect("wlan9", ssid, null) }
        assertTrue(pi.connections().none { it.ssid == ssid })
        assertFailsWith<PiCommandException> { pi.wifiConnect("wlan9", ssid, "short") }

        assertNull(pi.accessPoint("wlan9"))
        val ap = AccessPointConfig("wlan9", "Zep: \"Car\" ☀", "desert dust 1", WifiBand.BAND_5GHZ, 44, hidden = true, address = "192.168.50.1/24")
        val noRadio = assertFailsWith<PiCommandException> { pi.startAccessPoint(ap) }
        println("startAccessPoint without a radio: ${noRadio.message}")
        assertFalse("property" in noRadio.message!!, "NetworkManager refused a property: ${noRadio.message}")
        // The profile is there, complete but for the password NetworkManager never got to ask for.
        assertEquals(ap.copy(password = null), pi.accessPoint("wlan9"))
        val profile = pi.connections().first { it.name == "pinet-ap-wlan9" }
        assertTrue(profile.isAccessPoint)
        assertEquals("Zep: \"Car\" ☀", profile.ssid)
        assertEquals(Ipv4Config(Ipv4Method.SHARED, address = "192.168.50.1/24"), profile.ipv4)
        val stored = sh("nmcli -t -f 802-11-wireless-security.key-mgmt,802-11-wireless-security.proto,802-11-wireless-security.pairwise,802-11-wireless-security.group,802-11-wireless-security.pmf,connection.autoconnect-priority connection show pinet-ap-wlan9")
        assertContains(stored, "key-mgmt:wpa-psk")
        assertContains(stored, "proto:rsn")
        assertContains(stored, "pairwise:ccmp")
        assertContains(stored, "group:ccmp")
        assertContains(stored, "pmf:1")
        assertContains(stored, "autoconnect-priority:10")

        // Updating it in place, to an open network on 2.4 GHz.
        val open = AccessPointConfig("wlan9", "Open Car", null, autoconnect = false)
        assertFailsWith<PiCommandException> { pi.startAccessPoint(open) }
        assertEquals(open, pi.accessPoint("wlan9"))
        assertEquals(profile.uuid, pi.connections().first { it.name == "pinet-ap-wlan9" }.uuid)

        // A password with characters the passwd-file cannot carry is stored directly, and read back intact.
        val odd = open.copy(password = " back\\slash: \"q\" ")
        assertFailsWith<PiCommandException> { pi.startAccessPoint(odd) }
        assertEquals(odd, pi.accessPoint("wlan9"))

        pi.stopAccessPoint("wlan9", forget = true)
        assertNull(pi.accessPoint("wlan9"))

        // An access point somebody else set up is recognised too.
        sh("nmcli connection add type wifi ifname wlan9 con-name 'Other AP' ssid Other 802-11-wireless.mode ap ipv4.method shared wifi-sec.key-mgmt wpa-psk wifi-sec.psk 'their password'")
        assertEquals(AccessPointConfig("wlan9", "Other", "their password"), pi.accessPoint("wlan9"))
        pi.stopAccessPoint("wlan9", forget = true)
        assertTrue(pi.connections().none { it.isAccessPoint })
    }

    @Test @Order(7)
    fun savedConnections() {
        val uuid = uuidOf("it-net1")
        pi.setConnectionActive(uuid, false)
        assertFalse(pi.connections().first { it.uuid == uuid }.active)
        assertEquals("disconnected", pi.devices().first { it.name == "veth1" }.state)
        pi.setConnectionActive(uuid, true)
        assertTrue(pi.connections().first { it.uuid == uuid }.active)

        pi.setIpv4(listOf(uuid), Ipv4Config(Ipv4Method.MANUAL, "192.168.9.2/24", "192.168.9.1", listOf("1.1.1.1", "8.8.8.8")))
        // NetworkManager reports "connected" a moment before the address is on the interface.
        var device = pi.devices().first { it.name == "veth1" }
        for (attempt in 1..20) {
            if (device.ipv4.isNotEmpty()) break
            Thread.sleep(250)
            device = pi.devices().first { it.name == "veth1" }
        }
        assertEquals(listOf("192.168.9.2/24"), device.ipv4)
        assertEquals("192.168.9.1", device.gateway)
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), device.dns)
        assertEquals(
            Ipv4Config(Ipv4Method.MANUAL, "192.168.9.2/24", "192.168.9.1", listOf("1.1.1.1", "8.8.8.8")),
            pi.connections().first { it.uuid == uuid }.ipv4,
        )
        // Switching method clears what the old one left behind.
        pi.setIpv4(listOf(uuid), Ipv4Config(Ipv4Method.LINK_LOCAL))
        assertEquals(Ipv4Config(Ipv4Method.LINK_LOCAL), pi.connections().first { it.uuid == uuid }.ipv4)
        assertFailsWith<PiCommandException> { pi.setIpv4(listOf(uuid), Ipv4Config(Ipv4Method.MANUAL)) }

        pi.disconnect("veth1")
        assertEquals("disconnected", pi.devices().first { it.name == "veth1" }.state)
        assertFailsWith<PiCommandException> { pi.disconnect("nosuch0") }

        sh("nmcli connection add type ethernet ifname veth1 con-name it-doomed autoconnect no")
        pi.deleteConnection(uuidOf("it-doomed"))
        assertTrue(pi.connections().none { it.name == "it-doomed" })
        assertFailsWith<PiCommandException> { pi.deleteConnection("00000000-0000-0000-0000-000000000000") }
    }

    @Test @Order(8)
    fun changingTheManagementLinkIsDeferred() {
        val profile = uuidOf(managementProfile)
        fun address() = pi.devices().first { it.name == managementDevice }.ipv4
        val started = System.currentTimeMillis()
        pi.setIpv4(listOf(profile), Ipv4Config(Ipv4Method.MANUAL, "$managementNet.3/24"))
        // Stored at once, applied a moment later, when the caller has had its answer.
        val took = System.currentTimeMillis() - started
        println("setIpv4 on the management link returned after $took ms")
        if (ssh == null) assertTrue(took < 1_900, "the call waited for the change")
        assertEquals("$managementNet.3/24", NmPiNetwork(admin).connections().first { it.uuid == profile }.ipv4.address)
        Thread.sleep(6_000)
        assertEquals(listOf("$managementNet.3/24"), NmPiNetwork(admin).devices().first { it.name == managementDevice }.ipv4)
        if (ssh != null) {
            // The address the session ran over is gone and the session with it; the Pi answers at the new one.
            assertFailsWith<java.io.IOException> { repeat(3) { shell.exec("true", timeoutMs = 5_000) } }
            shell.close()
            shell = connect(ssh.copy(host = "$managementNet.3"))
            pi = NmPiNetwork(shell)
            assertEquals(managementDevice, pi.probe().managementDevice)
        }
        assertEquals(listOf("$managementNet.3/24"), address())
        sh("nmcli connection modify $managementProfile ipv4.addresses $managementNet.2/24 && nmcli connection up $managementProfile")
        if (ssh != null) {
            shell.close()
            shell = connect(ssh)
            pi = NmPiNetwork(shell)
        }
    }

    /**
     * The way Wi-Fi passwords travel, tried with the one kind of secret that
     * works without a radio, an 802.1X password on a wired profile: through
     * the shell's stdin (and sudo, over SSH) into `nmcli … passwd-file
     * /dev/stdin`, from where NetworkManager must save it in the profile.
     * Needs wpa_supplicant in ROOT; activation itself then times out, as
     * nothing answers on the wire.
     */
    @Test @Order(10)
    fun secretsGivenOnStdinAreSavedByNetworkManager() {
        org.junit.jupiter.api.Assumptions.assumeTrue(admin.exec("command -v wpa_supplicant").ok, "no wpa_supplicant")
        admin.exec("mkdir -p /run/wpa_supplicant; setsid wpa_supplicant -u -s -O /run/wpa_supplicant >/dev/null 2>&1 </dev/null &")
        try {
            Thread.sleep(1_500)
            admin.exec("nmcli connection delete it-dot1x")
            sh("nmcli connection add type ethernet ifname veth1 con-name it-dot1x autoconnect no ipv4.method disabled ipv6.method disabled 802-1x.eap md5 802-1x.identity bob")
            val uuid = uuidOf("it-dot1x")
            val secret = "it's: a \"secret\" #1 ☀"
            val up = shell.exec(
                "LC_ALL=C.UTF-8 nmcli --wait 4 connection up $uuid ifname 'veth1' passwd-file /dev/stdin",
                sudo = true, stdin = "802-1x.identity:bob\n802-1x.password:$secret\n", timeoutMs = 20_000,
            )
            println("802.1X activation with nobody answering: ${up.stderr.trim()}")
            assertFalse("Secrets were required" in up.stderr, up.stderr)
            assertEquals("802-1x.password:$secret\n", sh("LC_ALL=C.UTF-8 nmcli -s -t -f 802-1x.password connection show $uuid"))
        } finally {
            admin.exec("nmcli connection delete it-dot1x; pkill wpa_supplicant")
        }
    }

    /**
     * With PINET_IT_CAPTURE=<directory>, saves what the commands [NmPiNetwork]
     * reads really print on this NetworkManager, as fixtures for [NmPiNetworkTest].
     */
    @Test @Order(9)
    @EnabledIfEnvironmentVariable(named = "PINET_IT_CAPTURE", matches = ".+")
    fun captureFixtures() {
        val dir = File(System.getenv("PINET_IT_CAPTURE")).apply { mkdirs() }
        fun save(name: String, text: String) = File(dir, name).writeText(text)
        for (name in listOf("Café: \"Zep\" \\net", "pinet-ap-wlan0")) admin.exec("nmcli connection delete ${shQuote(name)}")
        sh("nmcli connection modify it-net1 ipv4.method manual ipv4.addresses '192.168.9.2/24, 192.168.10.2/24' ipv4.gateway 192.168.9.1 ipv4.dns 1.1.1.1,8.8.8.8 && nmcli connection up it-net1")
        sh("LC_ALL=C.UTF-8 nmcli connection add type wifi ifname wlan0 con-name ${shQuote("Café: \"Zep\" \\net")} ssid ${shQuote("Café: \"Zep\" \\net")} wifi-sec.key-mgmt wpa-psk wifi-sec.psk 'pass:word 1'")
        val added = sh(
            "LC_ALL=C.UTF-8 nmcli connection add type wifi ifname wlan0 con-name pinet-ap-wlan0 ssid 'Zep Car: 1' " +
                "802-11-wireless.mode ap 802-11-wireless.band a 802-11-wireless.channel 44 802-11-wireless.hidden yes " +
                "ipv4.method shared ipv4.addresses 192.168.50.1/24 wifi-sec.key-mgmt wpa-psk wifi-sec.psk 'desert: dust\\1'",
        )
        save("add.txt", added)
        lease("c0")
        Thread.sleep(1_000)
        save("probe.txt", sh(NmPiNetwork.PROBE_COMMAND))
        save("devices.txt", sh(NmPiNetwork.DEVICES_COMMAND))
        save("profiles.txt", sh(NmPiNetwork.PROFILES_COMMAND))
        save("ap.txt", sh("LC_ALL=C.UTF-8 nmcli -s -t -f ${NmPiNetwork.AP_FIELDS} connection show pinet-ap-wlan0"))
        save("leases.txt", sh(NmPiNetwork.LEASES_COMMAND))
        save("up-no-device.err", admin.exec("LC_ALL=C.UTF-8 nmcli --wait 45 connection up pinet-ap-wlan0 ifname wlan0").stderr)
        save("delete-unknown.err", admin.exec("LC_ALL=C.UTF-8 nmcli connection delete 00000000-0000-0000-0000-000000000000").stderr)
        save("disconnect-unknown.err", admin.exec("LC_ALL=C.UTF-8 nmcli device disconnect nosuch0").stderr)
        save("native-range.txt", admin.exec("LC_ALL=C.UTF-8 nmcli -g ipv4.shared-dhcp-range connection show it-net0").let { "exit=${it.exitCode}\n${it.stdout}${it.stderr}" })
        save("dnsmasq-args.txt", sh("ps -eo args | grep '^/usr/sbin/dnsmasq.*listen-address=10.77.0.1'"))
        admin.exec("nmcli connection delete pinet-ap-wlan0 ${shQuote("Café: \"Zep\" \\net")}")
    }
}
