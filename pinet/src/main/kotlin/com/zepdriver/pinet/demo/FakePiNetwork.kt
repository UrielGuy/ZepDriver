package com.zepdriver.pinet.demo

import com.zepdriver.pinet.core.AccessPointConfig
import com.zepdriver.pinet.core.ConnectionProfile
import com.zepdriver.pinet.core.Device
import com.zepdriver.pinet.core.DeviceType
import com.zepdriver.pinet.core.DhcpLease
import com.zepdriver.pinet.core.DhcpServerConfig
import com.zepdriver.pinet.core.ExecResult
import com.zepdriver.pinet.core.Ipv4Config
import com.zepdriver.pinet.core.Ipv4Method
import com.zepdriver.pinet.core.PiCommandException
import com.zepdriver.pinet.core.PiNetwork
import com.zepdriver.pinet.core.PortalConfig
import com.zepdriver.pinet.core.Shell
import com.zepdriver.pinet.core.SystemInfo
import com.zepdriver.pinet.core.WifiNetwork

/*
 * DEMO MODE ONLY. An imaginary Pi kept in memory, so every screen can be
 * explored without hardware (the "Demo mode" button on debug builds). Nothing
 * here is used for a real connection; see PiNetDeps for the real wiring.
 */

/** A shell that goes nowhere. */
class FakeShell : Shell {
    @Volatile private var open = true
    override fun exec(command: String, sudo: Boolean, stdin: String?, timeoutMs: Long) = ExecResult(0, "", "")
    override val isConnected: Boolean get() = open
    override fun close() {
        open = false
    }
}

/** A Pi 4 with Ethernet-over-USB to the phone, on-board Wi-Fi joined to a home network, and a USB Wi-Fi stick. */
class FakePiNetwork : PiNetwork {
    private data class Profile(
        val name: String,
        val uuid: String,
        val type: String,
        var device: String?,
        var active: Boolean,
        var autoconnect: Boolean = true,
        var ipv4: Ipv4Config = Ipv4Config(Ipv4Method.AUTO),
        var ssid: String? = null,
        var ap: AccessPointConfig? = null,
    )

    private val profiles = mutableListOf(
        Profile("USB Gadget (client)", "uuid-usb0", "802-3-ethernet", "usb0", true),
        Profile("Wired connection 1", "uuid-eth0", "802-3-ethernet", "eth0", false),
        Profile("HomeNet", "uuid-home", "802-11-wireless", "wlan0", true, ssid = "HomeNet"),
        Profile("Workshop", "uuid-work", "802-11-wireless", null, false, ssid = "Workshop"),
    )
    private val dhcp = mutableMapOf<String?, DhcpServerConfig>()
    private val portals = mutableMapOf<String, PortalConfig>()
    private val air = listOf(
        WifiNetwork("HomeNet", "A4:91:B1:00:00:01", 78, "WPA2", 6, 2437, false),
        WifiNetwork("Workshop", "A4:91:B1:00:00:02", 55, "WPA2 WPA3", 36, 5180, false),
        WifiNetwork("CoffeeShop", "A4:91:B1:00:00:03", 34, "", 11, 2462, false),
    )
    private var nextUuid = 1

    private fun think() = Thread.sleep(350)

    private fun addressOf(profile: Profile): String? = when {
        !profile.active -> null
        profile.ipv4.method == Ipv4Method.SHARED -> profile.ipv4.address ?: "10.42.0.1/24"
        profile.ipv4.method == Ipv4Method.MANUAL -> profile.ipv4.address
        profile.ipv4.method == Ipv4Method.DISABLED -> null
        profile.device == "usb0" -> "192.168.42.17/24"
        else -> "192.168.1.20/24"
    }

    @Synchronized
    override fun probe(): SystemInfo {
        think()
        return SystemInfo(
            hostname = "demo-pi",
            model = "Raspberry Pi 4 Model B Rev 1.4 (demo)",
            os = "Debian GNU/Linux 13 (trixie)",
            networkManagerVersion = "1.52.1",
            sudoWorks = true,
            managementDevice = "usb0",
            problems = listOf("Demo mode: this Pi is imaginary and nothing is changed anywhere."),
        )
    }

    @Synchronized
    override fun devices(): List<Device> {
        think()
        val names = listOf("usb0" to DeviceType.ETHERNET, "eth0" to DeviceType.ETHERNET, "wlan0" to DeviceType.WIFI, "wlan1" to DeviceType.WIFI)
        return names.mapIndexed { index, (name, type) ->
            val profile = profiles.firstOrNull { it.active && it.device == name }
            val address = profile?.let(::addressOf)
            val client = profile != null && profile.ipv4.method == Ipv4Method.AUTO
            Device(
                name = name,
                type = type,
                state = when {
                    profile != null -> "connected"
                    name == "eth0" -> "unavailable"
                    else -> "disconnected"
                },
                connection = profile?.name,
                connectionUuid = profile?.uuid,
                mac = "DC:A6:32:00:00:%02X".format(index + 1),
                ipv4 = listOfNotNull(address),
                ipv6 = if (profile != null) listOf("fe80::dea6:32ff:fe00:${index + 1}/64") else emptyList(),
                gateway = if (client) address?.substringBeforeLast('.')?.plus(".1") else null,
                dns = if (client) listOfNotNull(address?.substringBeforeLast('.')?.plus(".1")) else emptyList(),
                isManagementLink = name == "usb0",
            )
        }
    }

    @Synchronized
    override fun connections(): List<ConnectionProfile> {
        think()
        return profiles.map {
            ConnectionProfile(it.name, it.uuid, it.type, it.device, it.active, it.autoconnect, it.ipv4, it.ssid, it.ap != null)
        }
    }

    @Synchronized
    override fun wifiScan(device: String?, rescan: Boolean): List<WifiNetwork> {
        if (rescan) Thread.sleep(1200) else think()
        val joined = profiles.filter { it.active && it.ap == null && (device == null || it.device == device) }.mapNotNull { it.ssid }
        return air.map { it.copy(inUse = it.ssid in joined) }
    }

    @Synchronized
    override fun wifiConnect(device: String, ssid: String, password: String?, hidden: Boolean) {
        think()
        val known = profiles.firstOrNull { it.ssid == ssid && it.ap == null }
        val seen = air.firstOrNull { it.ssid == ssid }
        if (known == null && seen != null && !seen.isOpen && password.isNullOrEmpty()) {
            throw PiCommandException("Secrets were required, but not provided.")
        }
        if (seen == null && !hidden) throw PiCommandException("No network with SSID '$ssid' found.")
        deactivate(device)
        val profile = known ?: Profile(ssid, "uuid-new-${nextUuid++}", "802-11-wireless", device, false, ssid = ssid).also(profiles::add)
        profile.device = device
        profile.active = true
    }

    private fun deactivate(device: String) = profiles.filter { it.device == device }.forEach { it.active = false }

    @Synchronized
    override fun disconnect(device: String) {
        think()
        deactivate(device)
    }

    private fun find(uuid: String) = profiles.firstOrNull { it.uuid == uuid }
        ?: throw PiCommandException("Error: unknown connection '$uuid'.")

    @Synchronized
    override fun setConnectionActive(uuid: String, active: Boolean) {
        think()
        val profile = find(uuid)
        if (active) {
            val device = profile.device ?: "wlan0"
            deactivate(device)
            profile.device = device
        }
        profile.active = active
    }

    @Synchronized
    override fun deleteConnection(uuid: String) {
        think()
        profiles.remove(find(uuid))
    }

    @Synchronized
    override fun setIpv4(uuids: List<String>, config: Ipv4Config) {
        think()
        uuids.forEach { find(it).ipv4 = config }
    }

    @Synchronized
    override fun accessPoint(device: String): AccessPointConfig? {
        think()
        return profiles.firstOrNull { it.ap?.device == device }?.ap
    }

    @Synchronized
    override fun startAccessPoint(config: AccessPointConfig) {
        think()
        if (config.device !in listOf("wlan0", "wlan1")) throw PiCommandException("${config.device} is not a Wi-Fi device.")
        deactivate(config.device)
        profiles.removeAll { it.ap?.device == config.device }
        profiles += Profile(
            name = "pinet-ap-${config.device}",
            uuid = "uuid-ap-${config.device}",
            type = "802-11-wireless",
            device = config.device,
            active = true,
            autoconnect = config.autoconnect,
            ipv4 = Ipv4Config(Ipv4Method.SHARED, config.address),
            ssid = config.ssid,
            ap = config,
        )
    }

    @Synchronized
    override fun stopAccessPoint(device: String, forget: Boolean) {
        think()
        val profile = profiles.firstOrNull { it.ap?.device == device }
            ?: throw PiCommandException("There is no access point on $device.")
        profile.active = false
        if (forget) profiles.remove(profile)
    }

    @Synchronized
    override fun dhcpServer(device: String?): DhcpServerConfig? {
        think()
        return dhcp[device]
    }

    @Synchronized
    override fun setDhcpServer(device: String?, config: DhcpServerConfig?) {
        think()
        if (config == null) dhcp.remove(device) else dhcp[device] = config
    }

    @Synchronized
    override fun leases(): List<DhcpLease> {
        think()
        val now = System.currentTimeMillis() / 1000
        return profiles.filter { it.active && it.ipv4.method == Ipv4Method.SHARED }.flatMap { profile ->
            val base = addressOf(profile)!!.substringBeforeLast('.')
            val device = profile.device ?: return@flatMap emptyList()
            listOf(
                DhcpLease(device, "$base.23", "5E:11:22:33:44:55", "pixel-8", now + 2400),
                DhcpLease(device, "$base.57", "B8:27:EB:12:34:56", null, now + 600),
            )
        }
    }

    @Synchronized
    override fun portals(): List<PortalConfig> {
        think()
        return portals.values.toList()
    }

    @Synchronized
    override fun setPortal(config: PortalConfig) {
        think()
        val served = profiles.any { it.active && it.device == config.device && it.ipv4.method == Ipv4Method.SHARED }
        if (!served) throw PiCommandException("${config.device} is not serving a shared network.")
        portals[config.device] = config
    }

    @Synchronized
    override fun removePortal(device: String) {
        think()
        portals.remove(device)
    }
}
