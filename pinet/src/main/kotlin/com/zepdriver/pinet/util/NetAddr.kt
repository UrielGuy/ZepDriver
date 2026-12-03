package com.zepdriver.pinet.util

/*
 * IPv4 text helpers for form validation. Pure Kotlin (no java.net lookups, so
 * nothing here can trigger a DNS query) and unit-tested on the JVM.
 */

/** A strict dotted quad as a 32-bit value, or null. Rejects "1.2.3", "01.2.3.4", "1.2.3.256". */
fun parseIpv4(text: String): Int? {
    val parts = text.split('.')
    if (parts.size != 4) return null
    var value = 0
    for (part in parts) {
        if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
        if (part.length > 1 && part[0] == '0') return null
        val octet = part.toInt()
        if (octet > 255) return null
        value = (value shl 8) or octet
    }
    return value
}

fun isIpv4(text: String): Boolean = parseIpv4(text) != null

fun formatIpv4(value: Int): String =
    "${value ushr 24 and 0xFF}.${value ushr 16 and 0xFF}.${value ushr 8 and 0xFF}.${value and 0xFF}"

/** An address with its prefix length, as in 192.168.50.1/24. */
data class Cidr(val address: Int, val prefix: Int) {
    val mask: Int get() = if (prefix == 0) 0 else -1 shl (32 - prefix)
    val network: Int get() = address and mask
    val broadcast: Int get() = network or mask.inv()

    fun contains(other: Int): Boolean = (other and mask) == network

    /** True when the address could be given to a machine: not the network or broadcast address of the subnet. */
    val isHostAddress: Boolean get() = prefix >= 31 || (address != network && address != broadcast)
}

/** Parses address/prefix with a prefix of 1 to 32. */
fun parseCidr(text: String): Cidr? {
    val slash = text.indexOf('/')
    if (slash <= 0) return null
    val address = parseIpv4(text.substring(0, slash)) ?: return null
    val prefixText = text.substring(slash + 1)
    if (prefixText.isEmpty() || prefixText.length > 2 || !prefixText.all { it in '0'..'9' }) return null
    val prefix = prefixText.toInt()
    if (prefix !in 1..32) return null
    return Cidr(address, prefix)
}

/** The address part of a CIDR string ("192.168.4.1/24" gives "192.168.4.1"). */
fun cidrAddress(cidr: String): String = cidr.substringBefore('/')

/** Splits a field holding several values separated by commas or spaces. */
fun splitList(text: String): List<String> =
    text.split(',', ' ', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }

/** dnsmasq lease times the Pi accepts: 45m, 12h, 7d or infinite. */
fun isLeaseTime(text: String): Boolean = text == "infinite" || Regex("[1-9][0-9]{0,5}[mhd]").matches(text)

/** A DNS search domain such as "lan" or "home.arpa". */
fun isDomainName(text: String): Boolean =
    text.length <= 253 && text.split('.').all { label ->
        label.length in 1..63 && label.all { it.isLetterOrDigit() && it.code < 128 || it == '-' } &&
            !label.startsWith('-') && !label.endsWith('-')
    }

/** A host to connect to: an IPv4 address, or a DNS/mDNS name. */
fun isHostOrAddress(text: String): Boolean = isIpv4(text) || (isDomainName(text) && text.any { it.isLetter() })

fun isPort(text: String): Boolean = text.toIntOrNull()?.let { it in 1..65535 } == true && text.all { it in '0'..'9' }

/** WPA2 passphrases are 8 to 63 characters; empty means an open network. */
fun isWifiPassword(text: String, allowOpen: Boolean): Boolean =
    if (text.isEmpty()) allowOpen else text.length in 8..63

/** An SSID is 1 to 32 bytes of UTF-8. */
fun isSsid(text: String): Boolean = text.isNotEmpty() && text.toByteArray(Charsets.UTF_8).size <= 32

/** A captive portal path: starts with "/", and has nothing a URL would need escaped by hand. */
fun isPortalPath(text: String): Boolean =
    text.startsWith("/") && text.none { it.isWhitespace() || it == '"' || it == '\'' || it == '<' || it == '>' }

/** The page clients are sent to, from the Pi's address on the served network. */
fun portalUrl(piAddress: String, port: Int, path: String): String =
    "http://${cidrAddress(piAddress)}" + (if (port == 80) "" else ":$port") + path

/**
 * Checks a DHCP range. Returns null when fine, otherwise which rule failed.
 * [subnet] is the Pi's address on that network when known.
 */
enum class RangeProblem { NEED_BOTH, BAD_ADDRESS, START_AFTER_END, OUTSIDE_SUBNET }

fun checkDhcpRange(start: String, end: String, subnet: Cidr?): RangeProblem? {
    if (start.isEmpty() && end.isEmpty()) return null
    if (start.isEmpty() || end.isEmpty()) return RangeProblem.NEED_BOTH
    val a = parseIpv4(start) ?: return RangeProblem.BAD_ADDRESS
    val b = parseIpv4(end) ?: return RangeProblem.BAD_ADDRESS
    // Compare as unsigned: addresses above 127.255.255.255 are negative Ints.
    if (Integer.compareUnsigned(a, b) > 0) return RangeProblem.START_AFTER_END
    if (subnet != null && !(subnet.contains(a) && subnet.contains(b))) return RangeProblem.OUTSIDE_SUBNET
    return null
}
