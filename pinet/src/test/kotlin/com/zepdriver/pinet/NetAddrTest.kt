package com.zepdriver.pinet

import com.zepdriver.pinet.util.RangeProblem
import com.zepdriver.pinet.util.checkDhcpRange
import com.zepdriver.pinet.util.formatIpv4
import com.zepdriver.pinet.util.isDomainName
import com.zepdriver.pinet.util.isHostOrAddress
import com.zepdriver.pinet.util.isLeaseTime
import com.zepdriver.pinet.util.isPort
import com.zepdriver.pinet.util.isPortalPath
import com.zepdriver.pinet.util.isSsid
import com.zepdriver.pinet.util.isWifiPassword
import com.zepdriver.pinet.util.parseCidr
import com.zepdriver.pinet.util.parseIpv4
import com.zepdriver.pinet.util.portalUrl
import com.zepdriver.pinet.util.splitList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetAddrTest {
    @Test
    fun parsesStrictDottedQuads() {
        assertEquals(0xC0A80101.toInt(), parseIpv4("192.168.1.1"))
        assertEquals(0, parseIpv4("0.0.0.0"))
        assertEquals(-1, parseIpv4("255.255.255.255"))
        for (bad in listOf("", "1.2.3", "1.2.3.4.5", "1.2.3.256", "01.2.3.4", "1..3.4", "a.b.c.d", "1.2.3.4 ", "1.2.3.-4", "1.2.3.4/24")) {
            assertNull(bad, parseIpv4(bad))
        }
        assertEquals("192.168.1.1", formatIpv4(parseIpv4("192.168.1.1")!!))
        assertEquals("255.0.0.10", formatIpv4(parseIpv4("255.0.0.10")!!))
    }

    @Test
    fun parsesCidr() {
        val cidr = parseCidr("192.168.50.1/24")!!
        assertEquals("192.168.50.0", formatIpv4(cidr.network))
        assertEquals("192.168.50.255", formatIpv4(cidr.broadcast))
        assertTrue(cidr.contains(parseIpv4("192.168.50.200")!!))
        assertFalse(cidr.contains(parseIpv4("192.168.51.1")!!))
        assertTrue(cidr.isHostAddress)
        assertFalse(parseCidr("192.168.50.0/24")!!.isHostAddress)
        assertFalse(parseCidr("192.168.50.255/24")!!.isHostAddress)
        assertTrue(parseCidr("10.0.0.1/32")!!.isHostAddress)
        assertTrue(parseCidr("10.0.0.0/31")!!.isHostAddress)
        assertEquals("10.12.194.0", formatIpv4(parseCidr("10.12.194.5/28")!!.network))
        assertEquals("128.0.0.0", formatIpv4(parseCidr("200.1.2.3/1")!!.network))
        for (bad in listOf("192.168.1.1", "192.168.1.1/", "192.168.1.1/33", "192.168.1.1/0", "/24", "192.168.1/24", "192.168.1.1/2x", "192.168.1.1/024")) {
            assertNull(bad, parseCidr(bad))
        }
    }

    @Test
    fun checksDhcpRanges() {
        val subnet = parseCidr("192.168.50.1/24")
        assertNull(checkDhcpRange("", "", subnet))
        assertNull(checkDhcpRange("192.168.50.10", "192.168.50.99", subnet))
        assertNull(checkDhcpRange("192.168.50.10", "192.168.50.10", subnet))
        assertNull(checkDhcpRange("10.0.0.2", "10.0.0.9", null))
        assertEquals(RangeProblem.NEED_BOTH, checkDhcpRange("192.168.50.10", "", subnet))
        assertEquals(RangeProblem.BAD_ADDRESS, checkDhcpRange("192.168.50.10", "nope", subnet))
        assertEquals(RangeProblem.START_AFTER_END, checkDhcpRange("192.168.50.99", "192.168.50.10", subnet))
        assertEquals(RangeProblem.OUTSIDE_SUBNET, checkDhcpRange("192.168.50.10", "192.168.51.10", subnet))
        // Addresses on both sides of 128.0.0.0 compare as unsigned.
        assertNull(checkDhcpRange("127.0.0.1", "128.0.0.1", null))
        assertEquals(RangeProblem.START_AFTER_END, checkDhcpRange("128.0.0.1", "127.0.0.1", null))
    }

    @Test
    fun validatesSmallFields() {
        assertEquals(listOf("1.1.1.1", "8.8.8.8", "9.9.9.9"), splitList(" 1.1.1.1, 8.8.8.8  9.9.9.9,"))
        assertTrue(splitList("  ").isEmpty())

        for (good in listOf("45m", "12h", "7d", "infinite")) assertTrue(good, isLeaseTime(good))
        for (bad in listOf("", "12", "0h", "12 h", "h", "1w", "Infinite", "-1h")) assertFalse(bad, isLeaseTime(bad))

        assertTrue(isDomainName("lan"))
        assertTrue(isDomainName("home.arpa"))
        assertFalse(isDomainName("home..arpa"))
        assertFalse(isDomainName("-lan"))
        assertFalse(isDomainName("my lan"))

        assertTrue(isHostOrAddress("192.168.1.20"))
        assertTrue(isHostOrAddress("raspberrypi.local"))
        assertTrue(isHostOrAddress("pi4"))
        assertFalse(isHostOrAddress("192.168.1"))
        assertFalse(isHostOrAddress("192.168.1.300"))
        assertFalse(isHostOrAddress("pi 4"))
        assertFalse(isHostOrAddress(""))

        assertTrue(isPort("22"))
        assertTrue(isPort("65535"))
        assertFalse(isPort("0"))
        assertFalse(isPort("65536"))
        assertFalse(isPort("+22"))
        assertFalse(isPort(""))

        assertTrue(isWifiPassword("", allowOpen = true))
        assertFalse(isWifiPassword("", allowOpen = false))
        assertFalse(isWifiPassword("1234567", allowOpen = true))
        assertTrue(isWifiPassword("12345678", allowOpen = false))
        assertTrue(isWifiPassword("x".repeat(63), allowOpen = false))
        assertFalse(isWifiPassword("x".repeat(64), allowOpen = false))

        assertTrue(isSsid("x".repeat(32)))
        assertFalse(isSsid("x".repeat(33)))
        assertFalse(isSsid("é".repeat(17))) // 34 bytes of UTF-8
        assertFalse(isSsid(""))

        assertTrue(isPortalPath("/"))
        assertTrue(isPortalPath("/welcome?from=wifi"))
        assertFalse(isPortalPath("welcome"))
        assertFalse(isPortalPath("/a b"))
    }

    @Test
    fun buildsPortalUrl() {
        assertEquals("http://10.42.0.1:8080/", portalUrl("10.42.0.1/24", 8080, "/"))
        assertEquals("http://10.42.0.1/hello", portalUrl("10.42.0.1/24", 80, "/hello"))
        assertNotNull(portalUrl("10.42.0.1", 8080, "/"))
    }
}
