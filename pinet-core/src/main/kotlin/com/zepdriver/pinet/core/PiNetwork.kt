package com.zepdriver.pinet.core

import java.io.IOException

/*
 * The contract between the app's screens and the code that drives the Pi.
 * The Pi runs Raspberry Pi OS Bookworm or newer, so everything goes through
 * NetworkManager (nmcli). Nothing is installed on the Pi except configuration
 * files and, for the captive portal, one small systemd service.
 *
 * Every function blocks, and throws PiCommandException with a message fit for
 * the user when the Pi refuses, or IOException when the connection drops.
 */

data class SystemInfo(
    val hostname: String,
    /** Such as "Raspberry Pi 4 Model B Rev 1.4"; empty when unknown. */
    val model: String,
    /** Such as "Debian GNU/Linux 12 (bookworm)". */
    val os: String,
    /** NetworkManager's version, or null when it is not installed or not running. */
    val networkManagerVersion: String?,
    /** Whether commands can run as root. */
    val sudoWorks: Boolean,
    /** The Pi-side interface this SSH session arrived on (from SSH_CONNECTION); null when unknown. */
    val managementDevice: String?,
    /** Things that will stop features from working, each a sentence for the user. Empty when all is well. */
    val problems: List<String>,
)

enum class DeviceType { WIFI, ETHERNET, BRIDGE, LOOPBACK, OTHER }

data class Device(
    /** Interface name, such as wlan0. */
    val name: String,
    val type: DeviceType,
    /** NetworkManager's state word: connected, disconnected, unavailable, unmanaged, connecting… */
    val state: String,
    /** Name and UUID of the active connection profile, if any. */
    val connection: String?,
    val connectionUuid: String?,
    val mac: String?,
    /** Addresses in CIDR form, such as 192.168.1.20/24. */
    val ipv4: List<String>,
    val ipv6: List<String>,
    val gateway: String?,
    val dns: List<String>,
    /** True for the interface this SSH session runs over: changing it can cut the app off. */
    val isManagementLink: Boolean,
)

enum class Ipv4Method { AUTO, MANUAL, SHARED, DISABLED, LINK_LOCAL }

/**
 * How a connection gets its IPv4 address. AUTO is a DHCP client; MANUAL is a
 * fixed [address]; SHARED makes the Pi the gateway, DHCP server and NAT for
 * that network ([address] then sets the Pi's address and the subnet handed out;
 * null lets NetworkManager pick 10.42.x.1/24).
 */
data class Ipv4Config(
    val method: Ipv4Method,
    /** CIDR form, such as 192.168.50.1/24. Required for MANUAL. */
    val address: String? = null,
    val gateway: String? = null,
    val dns: List<String> = emptyList(),
)

data class ConnectionProfile(
    val name: String,
    val uuid: String,
    /** NetworkManager's type word: 802-11-wireless, 802-3-ethernet… */
    val type: String,
    /** The interface the profile is tied to or active on; null when neither. */
    val device: String?,
    val active: Boolean,
    val autoconnect: Boolean,
    val ipv4: Ipv4Config,
    /** For Wi-Fi profiles. */
    val ssid: String? = null,
    /** True when the Wi-Fi profile is an access point. */
    val isAccessPoint: Boolean = false,
)

data class WifiNetwork(
    val ssid: String,
    val bssid: String,
    /** 0 to 100. */
    val signal: Int,
    /** NetworkManager's security text, such as "WPA2" or "WPA2 WPA3"; empty for an open network. */
    val security: String,
    val channel: Int,
    val frequencyMhz: Int,
    /** The Pi is connected to this one now. */
    val inUse: Boolean,
) {
    val isOpen: Boolean get() = security.isBlank() || security == "--"
}

enum class WifiBand { BAND_2_4GHZ, BAND_5GHZ }

data class AccessPointConfig(
    /** The Wi-Fi interface to serve on, such as wlan0. */
    val device: String,
    val ssid: String,
    /** WPA2 passphrase, 8 to 63 characters; null or empty for an open network. */
    val password: String?,
    val band: WifiBand = WifiBand.BAND_2_4GHZ,
    /** Null lets the driver choose. */
    val channel: Int? = null,
    val hidden: Boolean = false,
    /** The Pi's address on the network it serves, CIDR form; null lets NetworkManager pick. */
    val address: String? = null,
    /** Start the access point again after a reboot. */
    val autoconnect: Boolean = true,
)

/**
 * Settings for the DHCP server the Pi runs on SHARED connections. Null fields
 * keep NetworkManager's defaults.
 */
data class DhcpServerConfig(
    /** First and last address handed out; both or neither. */
    val rangeStart: String? = null,
    val rangeEnd: String? = null,
    /** dnsmasq form: 45m, 12h, 7d or infinite. */
    val leaseTime: String? = null,
    /** DNS servers told to clients; empty means the Pi itself. */
    val dnsServers: List<String> = emptyList(),
    /** Search domain told to clients. */
    val domain: String? = null,
)

data class DhcpLease(
    val device: String,
    val ip: String,
    val mac: String,
    val hostname: String?,
    /** Unix seconds; 0 for a lease that never ends. */
    val expiresAtEpochSec: Long,
)

/**
 * A captive portal on one served interface: anyone who joins is sent to the
 * user's own web app on the Pi at http://<pi's address on that network>:[port][path].
 */
data class PortalConfig(
    val device: String,
    /** The port the user's app listens on. */
    val port: Int,
    /** Path and optional query on that app; starts with "/". */
    val path: String = "/",
    /**
     * Answer every DNS name with the Pi, so the portal appears even with no
     * internet upstream and clients reach nothing else by name. False leaves
     * DNS alone: plain-HTTP requests are still redirected.
     */
    val catchAllDns: Boolean = true,
)

interface PiNetwork {
    /** Looks the Pi over. Cheap enough to call right after logging in. */
    @Throws(IOException::class) fun probe(): SystemInfo

    @Throws(IOException::class) fun devices(): List<Device>
    @Throws(IOException::class) fun connections(): List<ConnectionProfile>

    // Wi-Fi client
    /** Networks seen by [device] (every Wi-Fi device when null). [rescan] asks the radio to look again first. */
    @Throws(IOException::class) fun wifiScan(device: String? = null, rescan: Boolean = true): List<WifiNetwork>
    /** Joins [ssid], creating or reusing a profile. [password] null for an open network or a saved one. */
    @Throws(IOException::class) fun wifiConnect(device: String, ssid: String, password: String?, hidden: Boolean = false)
    /** Takes [device] off its network and keeps it off until asked again. */
    @Throws(IOException::class) fun disconnect(device: String)

    // Saved connections
    @Throws(IOException::class) fun setConnectionActive(uuid: String, active: Boolean)
    @Throws(IOException::class) fun deleteConnection(uuid: String)
    /** Applies [config] to each profile in [uuids], and re-applies it at once on those that are active. */
    @Throws(IOException::class) fun setIpv4(uuids: List<String>, config: Ipv4Config)

    // Access point
    /** The access point profile for [device], running or not; null when there is none. The password is included. */
    @Throws(IOException::class) fun accessPoint(device: String): AccessPointConfig?
    /** Creates or updates the access point on [config]'s device and starts it. */
    @Throws(IOException::class) fun startAccessPoint(config: AccessPointConfig)
    /** Stops the access point on [device]; [forget] also deletes its profile. */
    @Throws(IOException::class) fun stopAccessPoint(device: String, forget: Boolean = false)

    // DHCP server
    /** Settings for [device]'s shared network, or the defaults for all shared networks when [device] is null. Null when nothing is set. */
    @Throws(IOException::class) fun dhcpServer(device: String?): DhcpServerConfig?
    /** Stores settings as for [dhcpServer] and restarts the affected shared networks; null [config] removes them. Per-device settings win over the defaults. */
    @Throws(IOException::class) fun setDhcpServer(device: String?, config: DhcpServerConfig?)
    @Throws(IOException::class) fun leases(): List<DhcpLease>

    // Captive portal
    @Throws(IOException::class) fun portals(): List<PortalConfig>
    /** Turns the portal on for [config]'s device, replacing any portal already there. */
    @Throws(IOException::class) fun setPortal(config: PortalConfig)
    @Throws(IOException::class) fun removePortal(device: String)
}
