package com.zepdriver.pinet.core

/**
 * The dnsmasq drop-in files that carry DHCP server settings.
 *
 * NetworkManager starts one dnsmasq per shared interface with a fixed command
 * line (`--dhcp-range=<its own range>,60m … --conf-dir=/etc/NetworkManager/dnsmasq-shared.d`),
 * and every one of them reads the same directory. Settings for one interface
 * are told apart by the tag dnsmasq gives each DHCP request: the name of the
 * interface it arrived on.
 *
 *  - Range: `dhcp-range=tag:IFACE,…`. dnsmasq hands out addresses from ranges
 *    whose tag matches before it touches untagged ones, so this takes priority
 *    over the range NetworkManager put on the command line. That range cannot
 *    be removed, so it remains as overflow should ours fill up, and a client
 *    that asks for an address it held before from it still gets it.
 *  - Lease time: a `dhcp-host` matching every MAC address. The lease time on a
 *    `dhcp-range` line is no use, because an address inside both ranges takes
 *    its time from NetworkManager's.
 *  - DNS servers and domain: `dhcp-option`; a tagged option beats an untagged
 *    one, which is what makes per-device settings win over the defaults.
 *
 * This works the same on NetworkManager 1.42 (Bookworm) and 1.52 (Trixie), and
 * the files are the one place the settings are kept and read back from.
 * NetworkManager 1.52 added `ipv4.shared-dhcp-range` and
 * `ipv4.shared-dhcp-lease-time` to profiles; [NmPiNetwork.setDhcpServer] copies
 * the range into the former where it exists, purely to get rid of the overflow
 * range described above, and leaves the latter alone.
 */
internal object NmDhcpFiles {
    const val DIR = "/etc/NetworkManager/dnsmasq-shared.d"
    private const val ANY_MAC = "*:*:*:*:*:*"

    /** The file for [device], or the one holding defaults for all shared networks when null. */
    fun path(device: String?): String = if (device == null) "$DIR/pinet-dhcp.conf" else "$DIR/pinet-dhcp-$device.conf"

    private val leaseTime = Regex("(\\d{1,9})([mhdw]?)")
    private val domainName = Regex("[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?")

    /** [text] in seconds, null for "infinite". Throws when it is not a dnsmasq lease time. */
    private fun leaseSeconds(text: String): Long? {
        if (text == "infinite") return null
        val match = leaseTime.matchEntire(text)
            ?: throw PiCommandException("“$text” is not a lease time. Use a form such as 45m, 12h, 7d or infinite.")
        val unit = when (match.groupValues[2]) {
            "m" -> 60L
            "h" -> 3600L
            "d" -> 86_400L
            "w" -> 604_800L
            else -> 1L
        }
        return match.groupValues[1].toLong() * unit
    }

    /**
     * Checks [config] and throws a message for the user when dnsmasq would
     * reject or quietly ignore part of it. [deviceAddress] is the CIDR address
     * the device has now, when known.
     */
    fun validate(device: String?, config: DhcpServerConfig, deviceAddress: String?) {
        if ((config.rangeStart == null) != (config.rangeEnd == null)) {
            throw PiCommandException("Give both the first and the last address of the range, or neither.")
        }
        if (config.rangeStart != null && config.rangeEnd != null) {
            if (device == null) {
                throw PiCommandException(
                    "An address range belongs to one network, so it cannot be a default for all of them. Set it on a device.",
                )
            }
            val start = NmText.ipv4ToLong(config.rangeStart)
                ?: throw PiCommandException("“${config.rangeStart}” is not an IPv4 address.")
            val end = NmText.ipv4ToLong(config.rangeEnd)
                ?: throw PiCommandException("“${config.rangeEnd}” is not an IPv4 address.")
            if (start > end) throw PiCommandException("The range's first address is after its last.")
            val own = deviceAddress?.let { NmText.parseCidr(it) }
            if (own != null) {
                val (address, prefix) = own
                if (!NmText.sameSubnet(start, address, prefix) || !NmText.sameSubnet(end, address, prefix)) {
                    // dnsmasq would only log a warning and carry on with NetworkManager's range.
                    throw PiCommandException("The range must lie inside $device's network ($deviceAddress).")
                }
                if (address in start..end) {
                    throw PiCommandException("The range must not include the Pi's own address (${deviceAddress.substringBefore('/')}).")
                }
            }
        }
        config.leaseTime?.let {
            val seconds = leaseSeconds(it)
            if (seconds != null && seconds < 120) throw PiCommandException("The lease time must be at least 2 minutes.")
        }
        for (dns in config.dnsServers) {
            if (!NmText.isIpv4(dns)) throw PiCommandException("“$dns” is not an IPv4 address of a DNS server.")
        }
        config.domain?.let {
            if (!domainName.matches(it)) throw PiCommandException("“$it” is not a domain name.")
        }
    }

    fun isEmpty(config: DhcpServerConfig): Boolean =
        config.rangeStart == null && config.leaseTime == null && config.dnsServers.isEmpty() && config.domain == null

    /** The drop-in file for an already validated [config]. */
    fun render(device: String?, config: DhcpServerConfig): String {
        val tag = if (device == null) "" else "tag:$device,"
        val out = StringBuilder()
        out.append("# Managed by the PiNet app: DHCP server settings for ")
        out.append(if (device == null) "every shared network" else device)
        out.append(". Changes made here are overwritten.\n")
        if (config.rangeStart != null && config.rangeEnd != null) {
            out.append("dhcp-range=$tag${config.rangeStart},${config.rangeEnd}\n")
        }
        config.leaseTime?.let { out.append("dhcp-host=$ANY_MAC,$tag$it\n") }
        if (config.dnsServers.isNotEmpty()) {
            out.append("dhcp-option=${tag}option:dns-server,${config.dnsServers.joinToString(",")}\n")
        }
        config.domain?.let {
            out.append("dhcp-option=${tag}option:domain-name,$it\n")
            out.append("dhcp-option=${tag}option:domain-search,$it\n")
        }
        return out.toString()
    }

    /** Reads back what [render] wrote; lines it does not know are skipped. */
    fun parse(text: String): DhcpServerConfig {
        var config = DhcpServerConfig()
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val key = line.substringBefore('=')
            val values = line.substringAfter('=', "").split(',').filterNot { it.startsWith("tag:") }
            when (key) {
                "dhcp-range" -> if (values.size >= 2) config = config.copy(rangeStart = values[0], rangeEnd = values[1])
                "dhcp-host" -> if (values.size == 2 && values[0] == ANY_MAC) config = config.copy(leaseTime = values[1])
                "dhcp-option" -> when (values.firstOrNull()) {
                    "option:dns-server" -> config = config.copy(dnsServers = values.drop(1))
                    "option:domain-name" -> config = config.copy(domain = values.getOrNull(1))
                }
            }
        }
        return config
    }

    /**
     * Reads the lease files as printed by [NmPiNetwork.leases]' command: the
     * Pi's clock in Unix seconds, then for each file a "#path" line and its
     * contents. Leases that have run out are dropped.
     */
    fun parseLeases(output: String): List<DhcpLease> {
        val lines = output.lines()
        val now = lines.firstOrNull()?.trim()?.toLongOrNull() ?: 0L
        val leases = ArrayList<DhcpLease>()
        var device = ""
        for (line in lines.drop(1)) {
            if (line.startsWith("#")) {
                device = line.substringAfterLast("/dnsmasq-").removeSuffix(".leases")
                continue
            }
            // expiry, MAC, address, host name or "*", client ID or "*"
            val f = line.trim().split(Regex("\\s+"))
            if (f.size < 4 || !NmText.isIpv4(f[2])) continue
            val expires = f[0].toLongOrNull() ?: continue
            if (expires != 0L && expires < now) continue
            leases.add(DhcpLease(device, f[2], f[1].lowercase(), f[3].takeIf { it != "*" }, expires))
        }
        return leases
    }
}
