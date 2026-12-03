package com.zepdriver.pinet.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NmTextTest {
    @Test
    fun `terse lines split on unescaped colons only`() {
        assertEquals(listOf("a", "b", "c"), NmText.splitTerse("a:b:c"))
        assertEquals(listOf("", "AA:BB:CC:DD:EE:FF", "My: SSID", ""), NmText.splitTerse(":AA\\:BB\\:CC\\:DD\\:EE\\:FF:My\\: SSID:"))
        assertEquals(listOf("back\\slash", "x"), NmText.splitTerse("back\\\\slash:x"))
        assertEquals(listOf("ends with \\"), NmText.splitTerse("ends with \\"))
        assertEquals(listOf(""), NmText.splitTerse(""))
        assertEquals(listOf("Ünï¢ødé ☀ \"q\" 'p'", "WPA2"), NmText.splitTerse("Ünï¢ødé ☀ \"q\" 'p':WPA2"))
    }

    @Test
    fun `records keep colons in values and gather list entries`() {
        val records = NmText.records("A.NAME:My: \"Net\" \\o/\nA.EMPTY:\nIP4.ADDRESS[1]:10.0.0.1/24\nIP4.ADDRESS[2]:10.0.1.1/24\nA.DASH:--\n\nA.NAME:second\n")
        assertEquals(2, records.size)
        assertEquals("My: \"Net\" \\o/", records[0]["A.NAME"])
        assertNull(records[0]["A.EMPTY"])
        assertNull(records[0]["A.DASH"])
        assertNull(records[0]["A.MISSING"])
        assertEquals(listOf("10.0.0.1/24", "10.0.1.1/24"), records[0].list("IP4.ADDRESS"))
        assertEquals("second", records[1]["A.NAME"])
        assertEquals(emptyList(), NmText.records(""))
    }

    @Test
    fun `list values split on commas and spaces`() {
        assertEquals(listOf("192.168.9.2/24", "192.168.10.2/24"), NmText.listValue("192.168.9.2/24, 192.168.10.2/24"))
        assertEquals(listOf("1.1.1.1", "8.8.8.8"), NmText.listValue("1.1.1.1,8.8.8.8"))
        assertEquals(emptyList(), NmText.listValue(null))
    }

    @Test
    fun `failures are put in plain words`() {
        fun said(stderr: String, stdout: String = "") = NmText.failure(ExecResult(4, stdout, stderr))
        assertEquals("the password was not accepted", said("Error: Connection activation failed: Secrets were required, but not provided.\n"))
        assertEquals("the password was not accepted", said("Error: Connection activation failed: (7) Secrets were required, but not provided.\nHint: use journalctl\n"))
        assertEquals("that network is not in range", said("Error: No network with SSID 'x' found.\n"))
        assertEquals("NetworkManager (nmcli) is not installed on the Pi", said("sh: 1: nmcli: not found\n"))
        assertEquals("the command failed (exit code 4)", said(""))
        assertEquals("Device 'x' not found. not all devices found", said("Error: Device 'x' not found.\nError: not all devices found.\n"))
        assertEquals("only on stdout", said("", "Warning: something\nonly on stdout\n"))
    }

    @Test
    fun `names and addresses are checked`() {
        for (ok in listOf("wlan0", "eth0", "usb0", "br-lan", "enx00e04c680001", "wlan0.100", "end0")) assertEquals(ok, NmText.requireDevice(ok))
        for (bad in listOf("", "wlan 0", "wlan0;id", "../x", "-x", "averyveryverylongname", "wlan0\n", "a/b", "\$x")) {
            assertFailsWith<PiCommandException>(bad) { NmText.requireDevice(bad) }
        }
        assertTrue(NmText.isIpv4("192.168.1.1"))
        for (bad in listOf("192.168.1", "192.168.1.256", "1.2.3.4.5", "a.b.c.d", "1..2.3", "", " 1.2.3.4", "1.2.3.4/24")) {
            assertTrue(!NmText.isIpv4(bad), bad)
        }
        assertEquals(0xC0A83201L to 24, NmText.parseCidr("192.168.50.1/24"))
        for (bad in listOf("192.168.50.1", "192.168.50.1/33", "192.168.50.1/0", "192.168.50.1/x", "/24")) assertNull(NmText.parseCidr(bad), bad)
        assertTrue(NmText.sameSubnet(0x0A4D0064, 0x0A4D0001, 24))
        assertTrue(!NmText.sameSubnet(0x0A4D0164, 0x0A4D0001, 24))
        assertTrue(NmText.sameSubnet(0x0A4D0164, 0x0A4D0001, 16))
    }
}
