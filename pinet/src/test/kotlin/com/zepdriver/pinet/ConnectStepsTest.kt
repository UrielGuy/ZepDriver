package com.zepdriver.pinet

import com.zepdriver.pinet.link.UsbNet
import com.zepdriver.pinet.tether.TetherAbility
import com.zepdriver.pinet.vm.ConnectProgress
import com.zepdriver.pinet.vm.StepStatus
import com.zepdriver.pinet.vm.TetherDecision
import com.zepdriver.pinet.vm.TetherPhase
import com.zepdriver.pinet.vm.connectSteps
import com.zepdriver.pinet.vm.decideTether
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectStepsTest {
    private fun decide(
        ability: TetherAbility = TetherAbility.PROGRAMMATIC,
        canWrite: Boolean = true,
        phase: TetherPhase = TetherPhase.IDLE,
        present: Boolean = true,
        usable: Boolean = false,
        tried: Boolean = false,
        grace: Boolean = true,
    ) = decideTether(ability, canWrite, phase, present, usable, tried, grace)

    @Test
    fun nothingToDoWithoutCableOrOnceAddressed() {
        assertEquals(TetherDecision(TetherPhase.IDLE), decide(present = false, phase = TetherPhase.GUIDED))
        assertEquals(TetherDecision(TetherPhase.IDLE), decide(usable = true, phase = TetherPhase.STARTING))
    }

    @Test
    fun waitsForThePiToHandOutAnAddressFirst() {
        assertEquals(TetherDecision(TetherPhase.IDLE), decide(grace = false))
        assertEquals(TetherDecision(TetherPhase.IDLE), decide(grace = false, ability = TetherAbility.SETTINGS_ONLY))
    }

    @Test
    fun startsOnceWhenAllowed() {
        assertEquals(TetherDecision(TetherPhase.STARTING, startNow = true), decide())
        // Already asked: keep waiting, never ask twice.
        assertEquals(TetherDecision(TetherPhase.STARTING), decide(phase = TetherPhase.STARTING, tried = true))
        // Asked and it did not come up: the user takes over.
        assertEquals(TetherDecision(TetherPhase.GUIDED), decide(phase = TetherPhase.GUIDED, tried = true))
    }

    @Test
    fun asksForAccessThenStartsWhenItIsGranted() {
        assertEquals(TetherDecision(TetherPhase.NEED_ACCESS), decide(canWrite = false))
        assertEquals(
            TetherDecision(TetherPhase.STARTING, startNow = true),
            decide(canWrite = true, phase = TetherPhase.NEED_ACCESS),
        )
    }

    @Test
    fun guidesWhereTheAppCannotSwitch() {
        assertEquals(TetherDecision(TetherPhase.GUIDED), decide(ability = TetherAbility.SETTINGS_ONLY))
        assertEquals(TetherDecision(TetherPhase.GUIDED), decide(ability = TetherAbility.UNSUPPORTED, canWrite = false))
    }

    private val start = ConnectProgress(
        linkPresent = false,
        usable = false,
        tetherPhase = TetherPhase.IDLE,
        graceElapsed = false,
        candidates = 0,
        scanning = false,
        hostEntered = false,
        signingIn = false,
    )

    @Test
    fun checklistWalksThroughTheSteps() {
        var steps = connectSteps(start)
        assertEquals(StepStatus.WORKING, steps.link)
        assertEquals(StepStatus.WAITING, steps.tether)
        assertEquals(StepStatus.WAITING, steps.find)
        assertEquals(StepStatus.WAITING, steps.signIn)

        steps = connectSteps(start.copy(linkPresent = true))
        assertEquals(StepStatus.DONE, steps.link)
        assertEquals(StepStatus.WORKING, steps.tether)

        steps = connectSteps(start.copy(linkPresent = true, tetherPhase = TetherPhase.GUIDED))
        assertEquals(StepStatus.ACTION_NEEDED, steps.tether)
        assertEquals(StepStatus.WAITING, steps.find)

        steps = connectSteps(start.copy(linkPresent = true, usable = true, scanning = true))
        assertEquals(StepStatus.DONE, steps.tether)
        assertEquals(StepStatus.WORKING, steps.find)

        steps = connectSteps(start.copy(linkPresent = true, usable = true))
        assertEquals(StepStatus.ACTION_NEEDED, steps.find)

        steps = connectSteps(start.copy(linkPresent = true, usable = true, candidates = 1))
        assertEquals(StepStatus.DONE, steps.find)
        assertEquals(StepStatus.ACTION_NEEDED, steps.signIn)

        steps = connectSteps(start.copy(linkPresent = true, usable = true, candidates = 1, signingIn = true))
        assertEquals(StepStatus.WORKING, steps.signIn)
    }

    @Test
    fun typedAddressIsEnoughToSignIn() {
        assertEquals(StepStatus.ACTION_NEEDED, connectSteps(start.copy(hostEntered = true)).signIn)
    }

    @Test
    fun recognisesUsbNetworkFunctions() {
        assertTrue(UsbNet.isNetworkFunction(2, 6, 0)) // CDC ECM
        assertTrue(UsbNet.isNetworkFunction(2, 13, 0)) // CDC NCM
        assertTrue(UsbNet.isNetworkFunction(2, 2, 0xFF)) // RNDIS
        assertTrue(UsbNet.isNetworkFunction(0xE0, 1, 3)) // RNDIS
        assertTrue(UsbNet.isNetworkFunction(0xEF, 4, 1)) // RNDIS
        assertFalse(UsbNet.isNetworkFunction(2, 2, 1)) // CDC ACM serial port
        assertFalse(UsbNet.isNetworkFunction(10, 0, 0)) // CDC data, also used by serial ports
        assertFalse(UsbNet.isNetworkFunction(8, 6, 0x50)) // mass storage
        assertFalse(UsbNet.isNetworkFunction(0xE0, 1, 1)) // Bluetooth

        assertTrue(UsbNet.isKnownAdapter(0x0B95, 0x1790)) // ASIX AX88179
        assertTrue(UsbNet.isKnownAdapter(0x0BDA, 0x8153)) // Realtek RTL8153
        assertFalse(UsbNet.isKnownAdapter(0x0BDA, 0x0129)) // Realtek card reader
        assertTrue(UsbNet.isKnownAdapter(0x0525, 0xA4A2)) // Linux Ethernet gadget
        assertFalse(UsbNet.isKnownAdapter(0x1D6B, 0x0002)) // Linux root hub
    }

    @Test
    fun recognisesLinkInterfaceNames() {
        for (name in listOf("eth0", "eth1", "usb0", "rndis0", "ncm0", "eth10")) assertTrue(name, UsbNet.isLinkInterfaceName(name))
        for (name in listOf("wlan0", "lo", "rmnet_data0", "eth", "dummy0", "p2p0", "tun0", "usb0:1")) {
            assertFalse(name, UsbNet.isLinkInterfaceName(name))
        }
    }
}
