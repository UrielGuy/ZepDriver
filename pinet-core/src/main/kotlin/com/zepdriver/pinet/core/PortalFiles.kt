package com.zepdriver.pinet.core

/**
 * Everything the captive portal puts on the Pi. All of it is derived from the
 * per-device files in [CONF_DIR], which are the only state: the app reads them
 * back to learn which portals exist.
 *
 * How a phone that joins ends up at the user's web app:
 *  1. It asks DHCP for an address and gets the Pi as gateway and DNS server.
 *  2. It probes for internet with a plain-HTTP request to a well-known name
 *     (connectivitycheck.gstatic.com/generate_204, captive.apple.com/hotspot-detect.html,
 *     www.msftconnecttest.com/connecttest.txt, detectportal.firefox.com…).
 *  3. With catch-all DNS, the firewall hands the name lookup to the helper's
 *     own little DNS server, which answers every name with [DNS_ANSWER]. That
 *     address is deliberately not the Pi's: the phone sends the request to its
 *     gateway, the Pi, where the firewall can tell it from a request meant for
 *     the user's app, even when that app listens on port 80. (Doing this in
 *     NetworkManager's dnsmasq instead would hit every shared network at once,
 *     as they all read one configuration directory, and would miss phones with
 *     a hard-wired DNS server.)
 *  4. The firewall redirects the port-80 request to the helper, which answers
 *     302 to http://<the Pi's address on that network>:<port><path>. A
 *     redirect where "no content" or "Success" was expected is what makes the
 *     phone show its sign-in page, which then loads the app.
 *  5. HTTPS probes to [DNS_ANSWER] are refused at once rather than left to
 *     time out.
 *
 * DHCP option 114 (RFC 8910) is not sent: it must point at an HTTPS API, which
 * a Pi with no certificate cannot offer.
 */
internal object PortalFiles {
    const val CONF_DIR = "/etc/pinet/portal"
    const val SCRIPT_DIR = "/usr/local/lib/pinet"
    const val SCRIPT_PATH = "$SCRIPT_DIR/portal-redirect.py"
    const val RULES_PATH = "$CONF_DIR/pinet-portal.nft"
    const val UNIT = "pinet-portal.service"
    const val UNIT_PATH = "/etc/systemd/system/$UNIT"
    const val TABLE = "pinet_portal"

    /** TEST-NET-1 (RFC 5737): routable-looking, never a real host, never the Pi. */
    const val DNS_ANSWER = "192.0.2.1"

    /** Where the helper's listening ports are taken from; nothing well known lives here. */
    const val FIRST_HTTP_LISTEN = 47080
    const val FIRST_DNS_LISTEN = 47053

    fun confPath(device: String): String = "$CONF_DIR/$device.conf"

    /** One portal as stored on the Pi: the user's settings plus the helper ports that serve it. */
    data class Entry(val config: PortalConfig, val httpListen: Int, val dnsListen: Int?)

    fun validate(config: PortalConfig) {
        NmText.requireDevice(config.device)
        if (config.port !in 1..65535) throw PiCommandException("The port must be between 1 and 65535.")
        val path = config.path
        if (!path.startsWith("/") || path.length > 2000 || path.any { it < ' ' || it == '\u007f' }) {
            throw PiCommandException("The path must start with “/” and fit on one line.")
        }
    }

    /**
     * Gives [config] its helper ports: the ones it had in [existing] when they
     * are still usable, else the lowest free ones. No helper port may equal
     * any portal's app port, or the app could not be reached.
     */
    fun allocate(config: PortalConfig, existing: List<Entry>): Entry {
        val others = existing.filter { it.config.device != config.device }
        val previous = existing.firstOrNull { it.config.device == config.device }
        val taken = HashSet<Int>()
        others.forEach {
            taken.add(it.httpListen)
            it.dnsListen?.let(taken::add)
            taken.add(it.config.port)
        }
        taken.add(config.port)
        fun pick(wanted: Int?, first: Int): Int {
            val port = wanted?.takeIf { it !in taken } ?: generateSequence(first) { it + 1 }.first { it !in taken }
            taken.add(port)
            return port
        }
        val http = pick(previous?.httpListen, FIRST_HTTP_LISTEN)
        val dns = if (config.catchAllDns) pick(previous?.dnsListen, FIRST_DNS_LISTEN) else null
        return Entry(config, http, dns)
    }

    fun renderConf(entry: Entry): String = buildString {
        append("# Managed by the PiNet app: captive portal on ${entry.config.device}. Changes made here are overwritten.\n")
        append("DEVICE=${entry.config.device}\n")
        append("PORT=${entry.config.port}\n")
        append("URL_PATH=${entry.config.path}\n")
        append("HTTP_LISTEN=${entry.httpListen}\n")
        if (entry.dnsListen != null) {
            append("DNS_LISTEN=${entry.dnsListen}\n")
            append("DNS_ANSWER=$DNS_ANSWER\n")
        }
    }

    /** Null when [text] is not a usable portal file. */
    fun parseConf(text: String): Entry? {
        val values = HashMap<String, String>()
        for (line in text.lines()) {
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq > 0) values[line.substring(0, eq)] = line.substring(eq + 1)
        }
        val device = values["DEVICE"] ?: return null
        val port = values["PORT"]?.toIntOrNull() ?: return null
        val http = values["HTTP_LISTEN"]?.toIntOrNull() ?: return null
        val dns = values["DNS_LISTEN"]?.toIntOrNull()
        return Entry(PortalConfig(device, port, values["URL_PATH"] ?: "/", catchAllDns = dns != null), http, dns)
    }

    /** Parses the output of [LIST_COMMAND]. */
    fun parseConfs(output: String): List<Entry> =
        output.split(Regex("(?m)^#file .*$")).mapNotNull { parseConf(it) }.sortedBy { it.config.device }

    /** Prints every portal file, each after a "#file" line. Needs no root. */
    const val LIST_COMMAND =
        "for f in $CONF_DIR/*.conf; do if [ -f \"\$f\" ]; then echo \"#file \$f\"; cat \"\$f\"; fi; done; true"

    /**
     * The firewall rules for [entries], as a file for `nft -f`. Loading it
     * replaces our table in one transaction and touches no other: the rules
     * NetworkManager makes for shared networks (its own nftables tables, or
     * iptables chains) stay as they are.
     */
    fun renderRules(entries: List<Entry>): String = buildString {
        append("# Managed by the PiNet app: captive portal firewall rules. Changes made here are overwritten.\n")
        // Declaring the table first makes the delete succeed whether or not it was loaded before.
        append("table ip $TABLE\n")
        append("delete table ip $TABLE\n")
        append("table ip $TABLE {\n")
        append("\tchain prerouting {\n")
        append("\t\ttype nat hook prerouting priority dstnat; policy accept;\n")
        for (e in entries) {
            val dev = e.config.device
            // Web requests go to the helper, except those for the user's own app when it is on port 80.
            val notOurs = if (e.config.port == 80) "fib daddr type != local " else ""
            append("\t\tiifname \"$dev\" tcp dport 80 ${notOurs}redirect to :${e.httpListen}\n")
            if (e.dnsListen != null) append("\t\tiifname \"$dev\" udp dport 53 redirect to :${e.dnsListen}\n")
        }
        append("\t}\n")
        append("\tchain forward {\n")
        append("\t\ttype filter hook forward priority filter; policy accept;\n")
        for (e in entries.filter { it.dnsListen != null }) {
            val dev = e.config.device
            // Whatever else is sent to the made-up address fails at once instead of timing out.
            append("\t\tiifname \"$dev\" ip daddr $DNS_ANSWER meta l4proto tcp reject with tcp reset\n")
            append("\t\tiifname \"$dev\" ip daddr $DNS_ANSWER reject\n")
        }
        append("\t}\n")
        append("}\n")
    }

    /**
     * The systemd unit. It loads the firewall rules, then runs the helper as
     * an unprivileged throwaway user ("+" lines run as root). After a reboot
     * it comes back by itself; the rules name interfaces by name, so they may
     * be loaded before the interfaces exist.
     */
    fun renderUnit(nft: String, python3: String): String = """
        |# Managed by the PiNet app. Remove the captive portal in the app to uninstall this.
        |[Unit]
        |Description=PiNet captive portal (sends people who join the Pi's network to a web app on it)
        |After=network-pre.target nftables.service
        |
        |[Service]
        |ExecStartPre=+$nft -f $RULES_PATH
        |ExecStart=$python3 $SCRIPT_PATH $CONF_DIR
        |ExecStopPost=-+$nft delete table ip $TABLE
        |Restart=on-failure
        |RestartSec=2
        |DynamicUser=yes
        |
        |[Install]
        |WantedBy=multi-user.target
        |""".trimMargin()
}
