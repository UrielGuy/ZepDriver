package com.zepdriver.pinet.core

/**
 * [PiNetwork] for a Pi run by NetworkManager 1.42 or newer (Raspberry Pi OS
 * Bookworm, Trixie), driven with ordinary commands over [shell]. It keeps no
 * state of its own: everything is read back from the Pi each time.
 *
 * Reading needs no root; every change runs through sudo, because
 * NetworkManager does not let an SSH session change system connections.
 *
 * Things a caller should know:
 *  - [connections] leaves out the loopback profile.
 *  - [wifiScan] gives one entry per network name and security, the strongest
 *    access point of each (the one in use, when there is one).
 *  - Wi-Fi and access point passwords are fed to nmcli on its standard input
 *    (`passwd-file /dev/stdin`), so they never show in a process list or in
 *    sudo's log. The exception is a password with a backslash in it, or a
 *    space at either end, which that file format cannot carry: it is passed as
 *    an argument of a short-lived `nmcli connection modify` instead, still
 *    kept out of the SSH command line and sudo's log.
 *  - Changing something on the interface the SSH session runs over
 *    ([Device.isManagementLink]) is done last and detached from the session:
 *    the call returns normally once the change is scheduled, about two seconds
 *    before it happens, and the caller should expect the connection to drop
 *    and may have to find the Pi again at a new address. This covers [setIpv4]
 *    and the restart of a shared network in [setDhcpServer]. Nothing is rolled
 *    back if the new settings leave the Pi unreachable. Other calls that
 *    obviously cut the link ([disconnect], [setConnectionActive],
 *    [startAccessPoint] on that device) just run, and may end in an
 *    IOException when the session dies under them.
 *
 * DHCP server settings are dnsmasq drop-in files, see [NmDhcpFiles]; the
 * captive portal is described in [PortalFiles].
 */
class NmPiNetwork(private val shell: Shell) : PiNetwork {

    // ---------------------------------------------------------------- probe

    override fun probe(): SystemInfo {
        val facts = shell.exec(PROBE_COMMAND).stdout.lines().mapNotNull { line ->
            val eq = line.indexOf('=')
            if (eq > 0) line.substring(0, eq) to line.substring(eq + 1) else null
        }
        fun one(key: String): String = facts.firstOrNull { it.first == key }?.second?.trim().orEmpty()
        fun all(key: String): List<String> = facts.filter { it.first == key }.map { it.second }

        // A Shell may report a sudo that refuses us either way: as a failed command or by throwing.
        val sudoWorks = try {
            shell.exec("true", sudo = true).ok
        } catch (_: PiCommandException) {
            false
        }
        val have = all("have").toSet()
        val nmState = one("nm")
        val version = nmState.takeIf { it.startsWith("running:") }?.substringAfter(':')?.takeIf { it.isNotBlank() }
        val problems = ArrayList<String>()

        if ("nmcli" !in have) {
            problems.add("NetworkManager is not installed on this Pi. PiNet needs Raspberry Pi OS Bookworm or newer.")
        } else if (version == null) {
            problems.add(
                "NetworkManager is installed but not running, so PiNet cannot manage this Pi's network. " +
                    "Turn it on with raspi-config (Advanced Options, Network Config), or use Raspberry Pi OS Bookworm or newer.",
            )
        } else if (!versionAtLeast(version, 1, 42)) {
            problems.add("NetworkManager $version is older than 1.42 (Raspberry Pi OS Bookworm). Some features may not work.")
        }
        if (!sudoWorks) {
            problems.add("This user cannot run commands as root with sudo, so PiNet can look but not change anything.")
        }
        val hasWifi = all("dev").any { NmText.splitTerse(it).getOrNull(1) == "wifi" }
        // rfkill lines are type:soft:hard
        val wlanKills = all("rfkill").map { it.split(':') }.filter { it.getOrNull(0) == "wlan" }
        if (wlanKills.any { it.getOrNull(2) == "1" }) {
            problems.add("Wi-Fi is switched off by a hardware switch (rfkill).")
        } else if (wlanKills.any { it.getOrNull(1) == "1" }) {
            problems.add(
                "Wi-Fi is blocked (rfkill). On Raspberry Pi OS this usually means the Wi-Fi country is not set: " +
                    "set it with “sudo raspi-config nonint do_wifi_country XX”, XX being your country code.",
            )
        } else if (hasWifi && one("country") == "00") {
            problems.add("The Wi-Fi country is not set, which limits the channels an access point may use. Set it with raspi-config.")
        }
        if ("nmcli" in have && "dnsmasq" !in have) {
            problems.add(
                "dnsmasq is not installed, so access points and shared networks cannot hand out addresses. " +
                    "Install it with “sudo apt install dnsmasq-base”.",
            )
        }
        val missingForPortal = listOf("nft" to "nftables", "python3" to "python3", "systemctl" to "systemd").filter { it.first !in have }
        if (missingForPortal.isNotEmpty()) {
            problems.add("The captive portal needs ${missingForPortal.joinToString(" and ") { it.second }}, which this Pi does not have.")
        }

        return SystemInfo(
            hostname = one("hostname"),
            model = one("model"),
            os = one("os"),
            networkManagerVersion = version,
            sudoWorks = sudoWorks,
            managementDevice = managementDevice(one("ssh"), all("addr")),
            problems = problems,
        )
    }

    private fun versionAtLeast(version: String, major: Int, minor: Int): Boolean {
        val parts = version.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val (a, b) = (parts.getOrElse(0) { 0 }) to (parts.getOrElse(1) { 0 })
        return a > major || (a == major && b >= minor)
    }

    /** The server-side address in $SSH_CONNECTION ("client port server port"), without any IPv6 zone. */
    private fun sshServerAddress(sshConnection: String): String? =
        sshConnection.trim().split(' ').getOrNull(2)?.substringBefore('%')?.lowercase()?.takeIf { it.isNotEmpty() }

    /** Finds the interface holding the SSH server address in `ip -o addr show` lines. */
    private fun managementDevice(sshConnection: String, ipAddrLines: List<String>): String? {
        val server = sshServerAddress(sshConnection) ?: return null
        for (line in ipAddrLines) {
            // "2: eth0    inet 192.168.1.20/24 brd … scope global …"
            val f = line.trim().split(Regex("\\s+"))
            if (f.size >= 4 && f[3].substringBefore('/').lowercase() == server) return f[1]
        }
        return null
    }

    // ---------------------------------------------------- devices, profiles

    override fun devices(): List<Device> {
        val result = check(shell.exec(DEVICES_COMMAND), "Could not list the Pi's network devices")
        val out = result.stdout
        val server = sshServerAddress(out.lineSequence().firstOrNull().orEmpty().removePrefix("ssh="))
        return NmText.records(out.substringAfter('\n', "")).mapNotNull { r ->
            val name = r["GENERAL.DEVICE"] ?: return@mapNotNull null
            val ipv4 = r.list("IP4.ADDRESS")
            val ipv6 = r.list("IP6.ADDRESS")
            Device(
                name = name,
                type = when (r["GENERAL.TYPE"]) {
                    "wifi" -> DeviceType.WIFI
                    "ethernet" -> DeviceType.ETHERNET
                    "bridge" -> DeviceType.BRIDGE
                    "loopback" -> DeviceType.LOOPBACK
                    else -> DeviceType.OTHER
                },
                // "100 (connected)" in this form of output
                state = r["GENERAL.STATE"].orEmpty().let { s ->
                    if ('(' in s) s.substringAfter('(').substringBeforeLast(')') else s
                },
                connection = r["GENERAL.CONNECTION"],
                connectionUuid = r["GENERAL.CON-UUID"],
                mac = r["GENERAL.HWADDR"],
                ipv4 = ipv4,
                ipv6 = ipv6,
                gateway = r["IP4.GATEWAY"],
                dns = r.list("IP4.DNS"),
                isManagementLink = server != null && (ipv4 + ipv6).any { it.substringBefore('/').lowercase() == server },
            )
        }
    }

    override fun connections(): List<ConnectionProfile> {
        val result = check(shell.exec(PROFILES_COMMAND), "Could not list the Pi's saved connections")
        return NmText.records(result.stdout) { it == RECORD_END }.mapNotNull { r ->
            val uuid = r["connection.uuid"] ?: return@mapNotNull null
            val type = r["connection.type"].orEmpty()
            if (type == "loopback") return@mapNotNull null
            val state = r["GENERAL.STATE"]
            ConnectionProfile(
                name = r["connection.id"].orEmpty(),
                uuid = uuid,
                type = type,
                device = r["GENERAL.DEVICES"]?.substringBefore(',') ?: r["connection.interface-name"],
                active = state == "activated" || state == "activating",
                autoconnect = r["connection.autoconnect"] == "yes",
                ipv4 = Ipv4Config(
                    method = when (r["ipv4.method"]) {
                        "manual" -> Ipv4Method.MANUAL
                        "shared" -> Ipv4Method.SHARED
                        "disabled" -> Ipv4Method.DISABLED
                        "link-local" -> Ipv4Method.LINK_LOCAL
                        else -> Ipv4Method.AUTO
                    },
                    address = NmText.listValue(r["ipv4.addresses"]).firstOrNull(),
                    gateway = r["ipv4.gateway"],
                    dns = NmText.listValue(r["ipv4.dns"]),
                ),
                ssid = r["802-11-wireless.ssid"],
                isAccessPoint = r["802-11-wireless.mode"] == "ap",
            )
        }
    }

    // --------------------------------------------------------- Wi-Fi client

    override fun wifiScan(device: String?, rescan: Boolean): List<WifiNetwork> {
        val on = if (device == null) "" else " ifname ${shQuote(NmText.requireDevice(device))}"
        val list = "$NMCLI -t -f IN-USE,BSSID,SSID,CHAN,FREQ,SIGNAL,SECURITY device wifi list$on"
        var result = if (rescan) shell.exec("$list --rescan yes", sudo = true, timeoutMs = 60_000) else shell.exec("$list --rescan no")
        // A radio that is busy being an access point refuses to scan; what it last saw is still worth showing.
        if (rescan && !result.ok) result = shell.exec("$list --rescan no")
        check(result, "Could not scan for Wi-Fi networks")

        val best = LinkedHashMap<Pair<String, String>, WifiNetwork>()
        for (line in result.stdout.lines()) {
            val f = NmText.splitTerse(line)
            if (f.size < 7 || f[2].isEmpty()) continue // hidden networks have no name to show
            val network = WifiNetwork(
                ssid = f[2],
                bssid = f[1],
                signal = f[5].toIntOrNull() ?: 0,
                security = f[6].takeIf { it != "--" }.orEmpty(),
                channel = f[3].toIntOrNull() ?: 0,
                frequencyMhz = f[4].substringBefore(' ').toIntOrNull() ?: 0,
                inUse = f[0].trim() == "*",
            )
            val key = network.ssid to network.security
            val known = best[key]
            if (known == null || (network.inUse && !known.inUse) || (network.inUse == known.inUse && network.signal > known.signal)) {
                best[key] = network
            }
        }
        return best.values.sortedWith(compareByDescending<WifiNetwork> { it.inUse }.thenByDescending { it.signal })
    }

    override fun wifiConnect(device: String, ssid: String, password: String?, hidden: Boolean) {
        NmText.requireDevice(device)
        requireSsid(ssid)
        val what = "Could not join “$ssid”"
        val saved = connections().filter {
            it.type == WIFI_TYPE && !it.isAccessPoint && it.ssid == ssid && (it.device == null || it.device == device)
        }

        if (password.isNullOrEmpty()) {
            val known = saved.firstOrNull { it.device == device } ?: saved.firstOrNull()
            if (known != null) {
                check(activate(known.uuid, device, null), what)
                return
            }
            val uuid = addWifiProfile(device, ssid, hidden, keyMgmt = null, what)
            val up = activate(uuid, device, null)
            if (!up.ok) {
                deleteQuietly(uuid)
                throw PiCommandException("$what: ${NmText.failure(up)}.", up)
            }
            return
        }

        requirePassphrase(password)
        // A new profile is tried next to any saved one, which is only replaced once the new one has worked:
        // a mistyped password must not cost the user a profile that did work.
        val uuid = addWifiProfile(device, ssid, hidden, keyMgmtFor(device, ssid), what)
        val up = try {
            activate(uuid, device, password)
        } catch (e: PiCommandException) {
            deleteQuietly(uuid)
            throw e
        }
        if (!up.ok) {
            // nmcli leaves the profile behind when activation fails; it would only fail again at every boot.
            deleteQuietly(uuid)
            throw PiCommandException("$what: ${NmText.failure(up)}.", up)
        }
        makeSurePskIsSaved(uuid, password)
        saved.forEach { deleteQuietly(it.uuid) }
    }

    /** Adds a Wi-Fi client profile, not yet holding any password, and returns its UUID. */
    private fun addWifiProfile(device: String, ssid: String, hidden: Boolean, keyMgmt: String?, what: String): String {
        val args = StringBuilder("type wifi ifname ${shQuote(device)} con-name ${shQuote(ssid)} ssid ${shQuote(ssid)}")
        if (hidden) args.append(" 802-11-wireless.hidden yes")
        if (keyMgmt != null) args.append(" $SECURITY.key-mgmt $keyMgmt")
        val added = check(shell.exec("$NMCLI connection add $args", sudo = true), what)
        return UUID_IN_TEXT.findAll(added.stdout).lastOrNull()?.value
            ?: throw PiCommandException("$what: NetworkManager did not say which profile it made.", added)
    }

    /**
     * "sae" for a network that only offers WPA3, else "wpa-psk" (which also
     * joins WPA2/WPA3 mixed networks). Decided from what the radio last saw;
     * a network it has not seen, such as a hidden one, is taken to be WPA2.
     */
    private fun keyMgmtFor(device: String, ssid: String): String {
        val seen = shell.exec("$NMCLI -t -f SSID,SECURITY device wifi list ifname ${shQuote(device)} --rescan no")
        val securities = seen.stdout.lines().map { NmText.splitTerse(it) }.filter { it.size >= 2 && it[0] == ssid }.map { it[1] }
        if (securities.isNotEmpty() && securities.all { "802.1X" in it }) {
            throw PiCommandException("“$ssid” is an enterprise (802.1X) network, which PiNet cannot set up.")
        }
        val wpa3Only = securities.isNotEmpty() && securities.all { "WPA3" in it && "WPA2" !in it && "WPA1" !in it }
        return if (wpa3Only) "sae" else "wpa-psk"
    }

    /** Brings [uuid] up on [device]; [psk], when given, is the Wi-Fi password the profile does not hold yet. */
    private fun activate(uuid: String, device: String, psk: String?): ExecResult {
        val up = "$NMCLI --wait 45 connection up $uuid ifname ${shQuote(device)}"
        if (psk == null) return shell.exec(up, sudo = true, timeoutMs = ACTIVATE_TIMEOUT_MS)
        if (fitsPasswdFile(psk)) {
            // NetworkManager asks nmcli for the missing password, takes it from this "file" and saves it in the profile.
            return shell.exec("$up passwd-file /dev/stdin", sudo = true, stdin = "$SECURITY.psk:$psk\n", timeoutMs = ACTIVATE_TIMEOUT_MS)
        }
        storePsk(uuid, psk)
        return shell.exec(up, sudo = true, timeoutMs = ACTIVATE_TIMEOUT_MS)
    }

    /** nmcli's passwd-file trims the value and eats backslashes. */
    private fun fitsPasswdFile(psk: String): Boolean = '\\' !in psk && psk == psk.trim()

    private fun storePsk(uuid: String, psk: String) {
        // The password reaches nmcli as an argument, but only via this shell's stdin: it is in no log.
        val set = "IFS= read -r p; $NMCLI connection modify $uuid $SECURITY.psk \"\$p\""
        check(shell.exec(set, sudo = true, stdin = "$psk\n"), "Could not save the Wi-Fi password")
    }

    private fun storedPsk(uuid: String): String? =
        NmText.records(shell.exec("$NMCLI -s -t -f $SECURITY.psk connection show $uuid", sudo = true).stdout)
            .firstOrNull()?.get("$SECURITY.psk")

    /** A password given through passwd-file should have been saved by NetworkManager; if it was not, save it. */
    private fun makeSurePskIsSaved(uuid: String, psk: String) {
        if (storedPsk(uuid) != psk) storePsk(uuid, psk)
    }

    override fun disconnect(device: String) {
        NmText.requireDevice(device)
        check(shell.exec("$NMCLI device disconnect ${shQuote(device)}", sudo = true), "Could not disconnect $device")
    }

    // ---------------------------------------------------- saved connections

    override fun setConnectionActive(uuid: String, active: Boolean) {
        NmText.requireUuid(uuid)
        if (active) {
            check(shell.exec("$NMCLI --wait 45 connection up $uuid", sudo = true, timeoutMs = ACTIVATE_TIMEOUT_MS), "Could not start the connection")
        } else {
            check(shell.exec("$NMCLI connection down $uuid", sudo = true), "Could not stop the connection")
        }
    }

    override fun deleteConnection(uuid: String) {
        NmText.requireUuid(uuid)
        check(shell.exec("$NMCLI connection delete $uuid", sudo = true), "Could not delete the connection")
    }

    private fun deleteQuietly(uuid: String) {
        shell.exec("$NMCLI connection delete $uuid", sudo = true)
    }

    /**
     * Stores [config] in every profile of [uuids], then restarts those that
     * are active so it takes effect. If storing fails for some, the others
     * are still applied and the failures are reported together afterwards.
     * The profile on the management link goes last and detached (see the
     * class description).
     */
    override fun setIpv4(uuids: List<String>, config: Ipv4Config) {
        val settings = ipv4Settings(config)
        uuids.forEach { NmText.requireUuid(it) }
        val profiles = connections().associateBy { it.uuid }
        val failures = ArrayList<String>()
        val changed = ArrayList<ConnectionProfile>()
        for (uuid in uuids.distinct()) {
            val profile = profiles[uuid]
            if (profile == null) {
                failures.add("A connection that was to be changed no longer exists.")
                continue
            }
            val modified = shell.exec("$NMCLI connection modify $uuid ${args(settings)}", sudo = true)
            if (modified.ok) changed.add(profile) else failures.add("Could not change “${profile.name}”: ${NmText.failure(modified)}.")
        }
        failures.addAll(restart(changed.filter { it.active }))
        if (failures.isNotEmpty()) throw PiCommandException(failures.joinToString(" "))
    }

    /** The nmcli properties for [config]; fields the method has no use for are emptied so nothing stale stays behind. */
    private fun ipv4Settings(config: Ipv4Config): List<Pair<String, String>> {
        val address = config.address?.takeIf { it.isNotBlank() }
        val gateway = config.gateway?.takeIf { it.isNotBlank() }
        if (address != null && NmText.parseCidr(address) == null) {
            throw PiCommandException("“$address” is not an address in the form 192.168.50.1/24.")
        }
        if (gateway != null && !NmText.isIpv4(gateway)) throw PiCommandException("“$gateway” is not an IPv4 gateway address.")
        config.dns.forEach { if (!NmText.isIpv4(it)) throw PiCommandException("“$it” is not an IPv4 address of a DNS server.") }
        val dns = config.dns.joinToString(",")
        return when (config.method) {
            Ipv4Method.AUTO -> listOf(
                "ipv4.method" to "auto", "ipv4.addresses" to "", "ipv4.gateway" to "", "ipv4.dns" to dns,
                // Given DNS servers replace the ones DHCP brings, rather than being tried alongside them.
                "ipv4.ignore-auto-dns" to if (config.dns.isEmpty()) "no" else "yes",
            )
            Ipv4Method.MANUAL -> {
                if (address == null) throw PiCommandException("A fixed address is needed, in the form 192.168.50.20/24.")
                listOf(
                    "ipv4.method" to "manual", "ipv4.addresses" to address, "ipv4.gateway" to gateway.orEmpty(),
                    "ipv4.dns" to dns, "ipv4.ignore-auto-dns" to "no",
                )
            }
            // NetworkManager refuses a gateway on a shared connection: the Pi is the gateway.
            Ipv4Method.SHARED -> listOf(
                "ipv4.method" to "shared", "ipv4.addresses" to address.orEmpty(), "ipv4.gateway" to "",
                "ipv4.dns" to dns, "ipv4.ignore-auto-dns" to "no",
            )
            Ipv4Method.DISABLED, Ipv4Method.LINK_LOCAL -> listOf(
                "ipv4.method" to if (config.method == Ipv4Method.DISABLED) "disabled" else "link-local",
                "ipv4.addresses" to "", "ipv4.gateway" to "", "ipv4.dns" to "", "ipv4.ignore-auto-dns" to "no",
            )
        }
    }

    private fun args(settings: List<Pair<String, String>>): String =
        settings.joinToString(" ") { "${it.first} ${shQuote(it.second)}" }

    /**
     * Activates each of [profiles] again, which is the only way that reliably
     * applies a changed IPv4 method or restarts a shared network's dnsmasq
     * (`nmcli device reapply` reports success without doing either). The one
     * on the management link is done last, in the background. Returns a
     * sentence for each that failed.
     */
    private fun restart(profiles: List<ConnectionProfile>): List<String> {
        if (profiles.isEmpty()) return emptyList()
        val management = devices().firstOrNull { it.isManagementLink }?.name
        val failures = ArrayList<String>()
        val (last, first) = profiles.partition { management != null && it.device == management }
        for (p in first) {
            val up = shell.exec(upCommand(p), sudo = true, timeoutMs = ACTIVATE_TIMEOUT_MS)
            if (!up.ok) failures.add("“${p.name}” was changed but did not start again: ${NmText.failure(up)}.")
        }
        for (p in last) {
            // Survives the SSH session it is about to cut: no terminal, no open pipes, immune to hang-up.
            val later = "nohup sh -c ${shQuote("sleep 2; ${upCommand(p)}")} >/dev/null 2>&1 </dev/null &"
            val scheduled = shell.exec(later, sudo = true)
            if (!scheduled.ok) failures.add("“${p.name}” was changed but could not be restarted: ${NmText.failure(scheduled)}.")
        }
        return failures
    }

    private fun upCommand(p: ConnectionProfile): String =
        "$NMCLI --wait 45 connection up ${p.uuid}" + (p.device?.let { " ifname ${shQuote(it)}" } ?: "")

    // --------------------------------------------------------- access point

    private class FoundAp(val profile: ConnectionProfile, val config: AccessPointConfig)

    /**
     * The access point profile for [device]: ours by name if there is one,
     * else one that is running, else any Wi-Fi profile in AP mode that is tied
     * to the device or to none.
     */
    private fun findAp(device: String): FoundAp? {
        val candidates = connections().filter {
            it.type == WIFI_TYPE && it.isAccessPoint && (it.device == null || it.device == device)
        }
        val profile = candidates.firstOrNull { it.name == apProfileName(device) }
            ?: candidates.firstOrNull { it.active }
            ?: candidates.firstOrNull { it.device == device }
            ?: candidates.firstOrNull()
            ?: return null
        val shown = check(
            shell.exec("$NMCLI -s -t -f $AP_FIELDS connection show ${profile.uuid}", sudo = true),
            "Could not read the access point's settings",
        )
        val r = NmText.records(shown.stdout).firstOrNull() ?: return null
        val config = AccessPointConfig(
            device = device,
            ssid = r["802-11-wireless.ssid"].orEmpty(),
            password = r["$SECURITY.psk"],
            band = if (r["802-11-wireless.band"] == "a") WifiBand.BAND_5GHZ else WifiBand.BAND_2_4GHZ,
            channel = r["802-11-wireless.channel"]?.toIntOrNull()?.takeIf { it > 0 },
            hidden = r["802-11-wireless.hidden"] == "yes",
            address = NmText.listValue(r["ipv4.addresses"]).firstOrNull(),
            autoconnect = r["connection.autoconnect"] == "yes",
        )
        return FoundAp(profile, config)
    }

    override fun accessPoint(device: String): AccessPointConfig? = findAp(NmText.requireDevice(device))?.config

    /**
     * Makes or updates the access point profile and starts it. An access
     * point profile already on the device is reused, whoever made it; a new
     * one is named `pinet-ap-<device>`. When the password changes the profile
     * is made afresh, so that the new password can be handed over without
     * showing in a process list.
     *
     * The profile is WPA2 only (RSN, CCMP) with management frame protection
     * off: with NetworkManager's defaults (WPA1 allowed, PMF optional) phones
     * fail to join an access point on the Pi's Broadcom radio.
     */
    override fun startAccessPoint(config: AccessPointConfig) {
        val device = NmText.requireDevice(config.device)
        requireSsid(config.ssid)
        val psk = config.password?.takeIf { it.isNotEmpty() }
        psk?.let { requirePassphrase(it) }
        val channels = if (config.band == WifiBand.BAND_5GHZ) 32..177 else 1..14
        if (config.channel != null && config.channel !in channels) {
            throw PiCommandException("Channel ${config.channel} is not in the ${if (config.band == WifiBand.BAND_5GHZ) "5" else "2.4"} GHz band.")
        }
        val address = config.address?.takeIf { it.isNotBlank() }
        if (address != null && NmText.parseCidr(address) == null) {
            throw PiCommandException("“$address” is not an address in the form 192.168.50.1/24.")
        }
        val what = "Could not start the access point"

        var existing = findAp(device)
        val oldPsk = existing?.config?.password.orEmpty()
        if (existing != null && psk != null && oldPsk.isNotEmpty() && oldPsk != psk) {
            check(shell.exec("$NMCLI connection delete ${existing.profile.uuid}", sudo = true), what)
            existing = null
        }
        val needsPsk = psk != null && (existing == null || oldPsk != psk)

        val settings = ArrayList<Pair<String, String>>()
        settings += "connection.autoconnect" to if (config.autoconnect) "yes" else "no"
        // Ahead of any Wi-Fi client profile on the same radio, or the access point would not come back after a reboot.
        settings += "connection.autoconnect-priority" to if (config.autoconnect) "10" else "0"
        settings += "802-11-wireless.mode" to "ap"
        settings += "802-11-wireless.band" to if (config.band == WifiBand.BAND_5GHZ) "a" else "bg"
        // Empty lets NetworkManager choose; "0" is refused.
        settings += "802-11-wireless.channel" to (config.channel?.toString() ?: "")
        settings += "802-11-wireless.hidden" to if (config.hidden) "yes" else "no"
        settings += "ipv4.method" to "shared"
        settings += "ipv4.addresses" to address.orEmpty()
        settings += "ipv4.gateway" to ""
        if (psk != null) {
            settings += "$SECURITY.key-mgmt" to "wpa-psk"
            settings += "$SECURITY.proto" to "rsn"
            settings += "$SECURITY.pairwise" to "ccmp"
            settings += "$SECURITY.group" to "ccmp"
            settings += "$SECURITY.pmf" to "disable"
        }

        val uuid: String
        if (existing == null) {
            val add = "type wifi ifname ${shQuote(device)} con-name ${shQuote(apProfileName(device))} ssid ${shQuote(config.ssid)}"
            // Nobody gets IPv6 from a shared network; waiting for it would only delay the start.
            val added = check(shell.exec("$NMCLI connection add $add ${args(settings)} ipv6.method disabled", sudo = true), what)
            uuid = UUID_IN_TEXT.findAll(added.stdout).lastOrNull()?.value
                ?: throw PiCommandException("$what: NetworkManager did not say which profile it made.", added)
        } else {
            uuid = existing.profile.uuid
            settings += "802-11-wireless.ssid" to config.ssid
            val open = if (psk == null) " remove $SECURITY" else ""
            check(shell.exec("$NMCLI connection modify $uuid ${args(settings)}$open", sudo = true), what)
        }

        check(activate(uuid, device, if (needsPsk) psk else null), what)
        if (needsPsk && psk != null) makeSurePskIsSaved(uuid, psk)
    }

    override fun stopAccessPoint(device: String, forget: Boolean) {
        val ap = findAp(NmText.requireDevice(device))?.profile ?: return
        if (forget) {
            check(shell.exec("$NMCLI connection delete ${ap.uuid}", sudo = true), "Could not remove the access point")
        } else if (ap.active) {
            check(shell.exec("$NMCLI connection down ${ap.uuid}", sudo = true), "Could not stop the access point")
        }
    }

    private fun apProfileName(device: String) = "pinet-ap-$device"

    private fun requireSsid(ssid: String) {
        if (ssid.isEmpty() || ssid.toByteArray(Charsets.UTF_8).size > 32 || ssid.any { it < ' ' }) {
            throw PiCommandException("A network name must be 1 to 32 bytes long.")
        }
    }

    private fun requirePassphrase(password: String) {
        val isHexKey = password.length == 64 && password.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (!isHexKey && (password.length !in 8..63 || password.any { it < ' ' || it > '~' })) {
            throw PiCommandException("A Wi-Fi password must be 8 to 63 characters long (letters, digits and common symbols).")
        }
    }

    // ---------------------------------------------------------- DHCP server

    override fun dhcpServer(device: String?): DhcpServerConfig? {
        device?.let { NmText.requireDevice(it) }
        val text = readFile(NmDhcpFiles.path(device)) ?: return null
        return NmDhcpFiles.parse(text).takeUnless { NmDhcpFiles.isEmpty(it) }
    }

    /**
     * Writes (or, for a null or empty [config], removes) the dnsmasq drop-in
     * for [device], checks that dnsmasq accepts the directory as a whole —
     * putting the old file back if not, since a broken file would stop every
     * shared network from starting — and restarts the shared connections
     * concerned so their dnsmasq reads it. Clients are cut off for a moment
     * and ask for a new lease when they return.
     *
     * A range is honoured on any NetworkManager as the range new clients are
     * served from. Where NetworkManager knows `ipv4.shared-dhcp-range` (1.52
     * and newer) the range is also set on the active profile, making it the
     * only range; on older versions NetworkManager's own range (.10 to .254
     * of a /24) cannot be removed and stays as a reserve that is used when
     * ours is full or when a client insists on an address it had before.
     * A range cannot be a default for all networks ([device] null).
     */
    override fun setDhcpServer(device: String?, config: DhcpServerConfig?) {
        device?.let { NmText.requireDevice(it) }
        val what = "Could not change the DHCP settings"
        val path = NmDhcpFiles.path(device)
        val wanted = config?.takeUnless { NmDhcpFiles.isEmpty(it) }
        if (wanted != null) {
            val address = device?.let { d -> devices().firstOrNull { it.name == d }?.ipv4?.firstOrNull() }
            NmDhcpFiles.validate(device, wanted, address)
        }
        val before = readFile(path)
        if (wanted == null && before == null) return

        if (wanted != null) {
            writeRootFile(path, NmDhcpFiles.render(device, wanted), what)
            val test = shell.exec("dnsmasq --test --conf-file=/dev/null --conf-dir=${NmDhcpFiles.DIR}", sudo = true)
            if (!test.ok) {
                if (before != null) writeRootFile(path, before, what) else shell.exec("rm -f $path", sudo = true)
                throw PiCommandException("$what: dnsmasq does not accept them (${NmText.failure(test)}).", test)
            }
        } else {
            check(shell.exec("rm -f $path", sudo = true), what)
        }

        val shared = connections().filter {
            it.active && it.ipv4.method == Ipv4Method.SHARED && (device == null || it.device == device)
        }
        if (device != null) {
            val oldRange = before?.let { rangeText(NmDhcpFiles.parse(it)) }.orEmpty()
            val newRange = wanted?.let { rangeText(it) }.orEmpty()
            shared.forEach { mirrorRange(it.uuid, oldRange, newRange, what) }
        }
        val failures = restart(shared)
        if (failures.isNotEmpty()) throw PiCommandException(failures.joinToString(" "))
    }

    private fun rangeText(config: DhcpServerConfig): String =
        if (config.rangeStart != null && config.rangeEnd != null) "${config.rangeStart},${config.rangeEnd}" else ""

    /**
     * Keeps NetworkManager's own range (1.52+) in step with ours. A range that
     * is there but was not put there by us is only ever replaced, never
     * cleared.
     */
    private fun mirrorRange(uuid: String, oldRange: String, newRange: String, what: String) {
        val shown = shell.exec("$NMCLI -g ipv4.shared-dhcp-range connection show $uuid")
        if (!shown.ok) return // an older NetworkManager, which has no such property
        val current = shown.stdout.trim()
        if (current == newRange || (newRange.isEmpty() && current != oldRange)) return
        check(shell.exec("$NMCLI connection modify $uuid ipv4.shared-dhcp-range ${shQuote(newRange)}", sudo = true), what)
    }

    override fun leases(): List<DhcpLease> = NmDhcpFiles.parseLeases(shell.exec(LEASES_COMMAND, sudo = true).stdout)

    // ------------------------------------------------------- captive portal

    private fun portalEntries(): List<PortalFiles.Entry> = PortalFiles.parseConfs(shell.exec(PortalFiles.LIST_COMMAND).stdout)

    override fun portals(): List<PortalConfig> = portalEntries().map { it.config }

    /**
     * Installs or updates the portal for [config]'s device; see [PortalFiles]
     * for what ends up on the Pi. The device must be serving a shared network
     * right now. Clients are not disconnected. Should the service fail to
     * start, the device's portal is removed again before the error is thrown.
     */
    override fun setPortal(config: PortalConfig) {
        PortalFiles.validate(config)
        val device = config.device
        val what = "Could not set up the portal"
        if (connections().none { it.active && it.device == device && it.ipv4.method == Ipv4Method.SHARED }) {
            throw PiCommandException(
                "$device is not serving a shared network. Start an access point on it, or set its connection's IPv4 method to Shared, then add the portal.",
            )
        }
        val found = shell.exec(TOOLS_COMMAND, sudo = true).stdout.lines().map { it.trim() }.filter { it.startsWith("/") }
        fun tool(name: String, pkg: String): String = found.firstOrNull { it.substringAfterLast('/') == name }
            ?: throw PiCommandException("$what: the Pi has no $name. Install it with “sudo apt install $pkg”.")
        val nft = tool("nft", "nftables")
        val python3 = tool("python3", "python3")
        tool("systemctl", "systemd")

        val existing = portalEntries()
        val entry = PortalFiles.allocate(config, existing)
        val all = (existing.filter { it.config.device != device } + entry).sortedBy { it.config.device }

        writeRootFile(PortalFiles.SCRIPT_PATH, PORTAL_REDIRECT_PY, what, mode = "755")
        writeRootFile(PortalFiles.confPath(device), PortalFiles.renderConf(entry), what)
        writeRootFile(PortalFiles.RULES_PATH, PortalFiles.renderRules(all), what)
        writeRootFile(PortalFiles.UNIT_PATH, PortalFiles.renderUnit(nft, python3), what)
        try {
            check(shell.exec("$nft -c -f ${PortalFiles.RULES_PATH}", sudo = true), "$what: the firewall rules were refused")
            check(shell.exec(PORTAL_START_COMMAND, sudo = true, timeoutMs = 60_000), "$what: its service did not start")
        } catch (e: PiCommandException) {
            try {
                removePortal(device)
            } catch (_: PiCommandException) {
                // The first failure is the one worth reporting.
            }
            throw e
        }
    }

    /** Removes [device]'s portal, and the service, helper and firewall rules with the last one. */
    override fun removePortal(device: String) {
        NmText.requireDevice(device)
        val what = "Could not remove the portal"
        check(shell.exec("rm -f ${PortalFiles.confPath(device)}", sudo = true), what)
        val remaining = portalEntries()
        if (remaining.isEmpty()) {
            check(shell.exec(PORTAL_UNINSTALL_COMMAND, sudo = true, timeoutMs = 60_000), what)
        } else {
            writeRootFile(PortalFiles.RULES_PATH, PortalFiles.renderRules(remaining), what)
            check(shell.exec("systemctl restart ${PortalFiles.UNIT}", sudo = true, timeoutMs = 60_000), what)
        }
    }

    // -------------------------------------------------------------- helpers

    private fun check(result: ExecResult, what: String): ExecResult {
        if (!result.ok) throw PiCommandException("$what: ${NmText.failure(result)}.", result)
        return result
    }

    /** The file's text, or null when it is not there. */
    private fun readFile(path: String): String? = shell.exec("cat $path 2>/dev/null").takeIf { it.ok }?.stdout

    /**
     * Writes a root-owned file in one step. The temporary name starts with a
     * dot because dnsmasq reads every other file in its drop-in directory.
     */
    private fun writeRootFile(path: String, content: String, what: String, mode: String = "644") {
        val dir = path.substringBeforeLast('/')
        val tmp = "$dir/.pinet-tmp"
        check(
            shell.exec("mkdir -p $dir && cat > $tmp && chmod $mode $tmp && mv -f $tmp $path", sudo = true, stdin = content),
            what,
        )
    }

    internal companion object {
        /** UTF-8 so names with accents come through; C so messages are in English and can be recognised. */
        const val NMCLI = "LC_ALL=C.UTF-8 nmcli"
        const val WIFI_TYPE = "802-11-wireless"
        const val SECURITY = "802-11-wireless-security"
        const val ACTIVATE_TIMEOUT_MS = 75_000L
        const val RECORD_END = "=="
        val UUID_IN_TEXT = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

        const val AP_FIELDS = "connection.autoconnect,802-11-wireless.ssid,802-11-wireless.band,802-11-wireless.channel," +
            "802-11-wireless.hidden,$SECURITY.psk,ipv4.addresses"

        /** One round trip for everything [probe] reports, as key=value lines. sbin is not on a plain user's PATH on Debian. */
        val PROBE_COMMAND = """
            |export PATH="${'$'}PATH:/usr/sbin:/sbin" LC_ALL=C.UTF-8
            |echo "hostname=${'$'}(hostname 2>/dev/null || cat /etc/hostname 2>/dev/null)"
            |echo "model=${'$'}(tr -d '\0' </proc/device-tree/model 2>/dev/null)"
            |echo "os=${'$'}(. /etc/os-release 2>/dev/null; echo "${'$'}PRETTY_NAME")"
            |echo "ssh=${'$'}SSH_CONNECTION"
            |for t in nmcli dnsmasq nft python3 systemctl; do command -v ${'$'}t >/dev/null 2>&1 && echo "have=${'$'}t"; done
            |echo "nm=${'$'}(nmcli -t -f RUNNING,VERSION general 2>/dev/null)"
            |echo "country=${'$'}(iw reg get 2>/dev/null | sed -n 's/^country \([^:]*\):.*/\1/p' | head -n 1)"
            |for r in /sys/class/rfkill/rfkill*; do [ -e "${'$'}r/type" ] && echo "rfkill=${'$'}(cat "${'$'}r/type"):${'$'}(cat "${'$'}r/soft"):${'$'}(cat "${'$'}r/hard")"; done
            |ip -o addr show 2>/dev/null | sed 's/^/addr=/'
            |nmcli -t -f DEVICE,TYPE device 2>/dev/null | sed 's/^/dev=/'
            |true
            |""".trimMargin()

        const val DEVICES_COMMAND = "echo \"ssh=\$SSH_CONNECTION\"; $NMCLI -t -f GENERAL.DEVICE,GENERAL.TYPE,GENERAL.STATE," +
            "GENERAL.CONNECTION,GENERAL.CON-UUID,GENERAL.HWADDR,IP4.ADDRESS,IP4.GATEWAY,IP4.DNS,IP6.ADDRESS device show"

        const val PROFILE_FIELDS = "connection.id,connection.uuid,connection.type,connection.interface-name," +
            "connection.autoconnect,ipv4.method,ipv4.addresses,ipv4.gateway,ipv4.dns,802-11-wireless.ssid," +
            "802-11-wireless.mode,GENERAL.DEVICES,GENERAL.STATE"

        /** Every profile in full, each followed by a [RECORD_END] line. */
        const val PROFILES_COMMAND = "uuids=\$($NMCLI -g UUID connection show) || exit 1; " +
            "for u in \$uuids; do $NMCLI -t -f $PROFILE_FIELDS connection show \"\$u\"; echo $RECORD_END; done"

        /** The Pi's clock, then each lease file NetworkManager's dnsmasq keeps, after a "#path" line. */
        const val LEASES_COMMAND = "date +%s; for f in /var/lib/NetworkManager/dnsmasq-*.leases; do " +
            "if [ -f \"\$f\" ]; then echo \"#\$f\"; cat \"\$f\"; fi; done; true"

        const val TOOLS_COMMAND = "PATH=\"\$PATH:/usr/sbin:/sbin\"; command -v nft; command -v python3; command -v systemctl; true"

        // "sleep 1": a service whose program dies at once is still "active" for an instant.
        const val PORTAL_START_COMMAND = "systemctl daemon-reload && systemctl enable -q ${PortalFiles.UNIT} && " +
            "systemctl restart ${PortalFiles.UNIT} && sleep 1 && systemctl is-active -q ${PortalFiles.UNIT}"

        const val PORTAL_UNINSTALL_COMMAND = "systemctl disable -q --now ${PortalFiles.UNIT} 2>/dev/null; " +
            "PATH=\"\$PATH:/usr/sbin:/sbin\" nft delete table ip ${PortalFiles.TABLE} 2>/dev/null; " +
            "rm -f ${PortalFiles.UNIT_PATH} ${PortalFiles.SCRIPT_PATH} ${PortalFiles.RULES_PATH} && " +
            "{ rmdir ${PortalFiles.CONF_DIR} /etc/pinet ${PortalFiles.SCRIPT_DIR} 2>/dev/null; systemctl daemon-reload; true; }"
    }
}
