package com.zepdriver.pinet.core

/** Reading nmcli's terse output, and checking what the user typed before it goes near a shell. */
internal object NmText {

    /**
     * Splits one line of `nmcli -t` tabular output. Fields are separated by
     * ":"; a colon or backslash inside a value comes escaped with a backslash.
     */
    fun splitTerse(line: String): List<String> {
        val fields = ArrayList<String>()
        val field = StringBuilder()
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '\\' && i + 1 < line.length -> {
                    field.append(line[i + 1])
                    i++
                }
                c == ':' -> {
                    fields.add(field.toString())
                    field.setLength(0)
                }
                else -> field.append(c)
            }
            i++
        }
        fields.add(field.toString())
        return fields
    }

    /**
     * One record of `nmcli -t` multi-line output (`device show`, `connection
     * show ID`): "KEY:value" lines, where the value is NOT escaped and may
     * itself hold colons. A key repeats as KEY[1], KEY[2]… for lists.
     */
    class Record(private val lines: List<Pair<String, String>>) {
        operator fun get(key: String): String? =
            lines.firstOrNull { it.first == key }?.second?.takeIf { it.isNotEmpty() && it != "--" }

        /** Values of KEY[1], KEY[2]… in order. */
        fun list(key: String): List<String> =
            lines.filter { it.first.startsWith("$key[") && it.second.isNotEmpty() }.map { it.second }

        val isEmpty: Boolean get() = lines.isEmpty()
    }

    /** Splits multi-line output into records at lines for which [isSeparator] holds. */
    fun records(output: String, isSeparator: (String) -> Boolean = { it.isBlank() }): List<Record> {
        val records = ArrayList<Record>()
        var current = ArrayList<Pair<String, String>>()
        for (line in output.lines()) {
            if (isSeparator(line)) {
                if (current.isNotEmpty()) records.add(Record(current))
                current = ArrayList()
                continue
            }
            val colon = line.indexOf(':')
            if (colon > 0) current.add(line.substring(0, colon) to line.substring(colon + 1))
        }
        if (current.isNotEmpty()) records.add(Record(current))
        return records
    }

    /** Splits a list value such as "1.1.1.1,8.8.8.8" or "10.0.0.1/24, 10.0.1.1/24". */
    fun listValue(value: String?): List<String> =
        value.orEmpty().split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * What went wrong, in nmcli's own words but without its "Error:" prefix
     * and journalctl hints; common causes are reworded for someone who has
     * never seen nmcli.
     */
    fun failure(result: ExecResult): String {
        val lines = (result.stderr.lines() + result.stdout.lines())
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("Hint:") && !it.startsWith("Warning:") }
            .map { it.removePrefix("Error: ") }
        val text = lines.distinct().joinToString(" ")
        return when {
            text.isEmpty() -> "the command failed (exit code ${result.exitCode})"
            "Secrets were required" in text || "802-11-wireless-security.psk: property is invalid" in text ->
                "the password was not accepted"
            "No network with SSID" in text -> "that network is not in range"
            "not authorized" in text.lowercase() || "Not authorized" in text ->
                "this user may not change network settings (sudo is needed)"
            "NetworkManager is not running" in text -> "NetworkManager is not running on the Pi"
            "command not found" in text || "nmcli: not found" in text ->
                "NetworkManager (nmcli) is not installed on the Pi"
            else -> text.trimEnd('.')
        }
    }

    private val deviceName = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,14}")
    private val uuid = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

    /** Interface names end up in file names and firewall rules, so only plain ones are let through. */
    fun requireDevice(name: String): String {
        if (!deviceName.matches(name)) throw PiCommandException("“$name” is not a usable network interface name.")
        return name
    }

    fun requireUuid(value: String): String {
        if (!uuid.matches(value)) throw PiCommandException("“$value” is not a connection ID.")
        return value
    }

    /** The address as a number, or null when [s] is not a dotted IPv4 address. */
    fun ipv4ToLong(s: String): Long? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        var n = 0L
        for (p in parts) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            val octet = p.toInt()
            if (octet > 255) return null
            n = n * 256 + octet
        }
        return n
    }

    fun isIpv4(s: String): Boolean = ipv4ToLong(s) != null

    /** Address and prefix length of "a.b.c.d/n", or null when malformed. */
    fun parseCidr(s: String): Pair<Long, Int>? {
        val slash = s.indexOf('/')
        if (slash < 0) return null
        val address = ipv4ToLong(s.substring(0, slash)) ?: return null
        val prefix = s.substring(slash + 1).toIntOrNull()?.takeIf { it in 1..32 } ?: return null
        return address to prefix
    }

    fun sameSubnet(a: Long, b: Long, prefix: Int): Boolean {
        val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        return (a and mask) == (b and mask)
    }
}
