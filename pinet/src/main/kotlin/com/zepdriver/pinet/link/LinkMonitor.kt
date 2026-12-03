package com.zepdriver.pinet.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory

/** How the phone holds an address on a wired/USB interface. */
enum class LinkMode {
    /** The interface exists but has no IPv4 address yet: tethering is off and nothing answered DHCP. */
    NO_ADDRESS,

    /** The phone serves this interface (Ethernet or USB tethering): the Pi takes its address from the phone. */
    TETHERED,

    /** The phone is an ordinary Ethernet client here: the Pi (or a router) handed it an address. */
    CLIENT,
}

data class LinkIface(
    val name: String,
    val address: Inet4Address?,
    val prefixLength: Int,
    val mode: LinkMode,
)

data class LinkState(
    /** A USB network adapter is plugged in; its product name or ID. Null when none is seen. */
    val usbAdapter: String? = null,
    val ifaces: List<LinkIface> = emptyList(),
) {
    /** Something that looks like the cable to the Pi is there. */
    val present: Boolean get() = usbAdapter != null || ifaces.isNotEmpty()

    /** Interfaces the Pi can be searched on. */
    val usable: List<LinkIface> get() = ifaces.filter { it.address != null }

    /**
     * The adapter came up as usbN and has no address. Before Android 15 the Ethernet service only
     * manages interfaces named ethN, so tethering can never start on it (EthernetTracker.java:
     * the default interface regex is "eth\\d+" on T and U, "(usb|eth)\\d+" from V; OEMs can override it).
     */
    val ignoredUsbName: Boolean
        get() = Build.VERSION.SDK_INT < 35 && usable.isEmpty() && ifaces.any { it.name.startsWith("usb") }
}

/**
 * Watches for the USB/Ethernet link to the Pi without any privileged permission. Three sources:
 *
 *  - [NetworkInterface], polled. Apps targeting API 30+ still get interface names and addresses
 *    (bionic builds the list from RTM_GETADDR), but no MAC addresses, and an interface with no
 *    address at all is invisible. An Ethernet interface that is up normally has an IPv6
 *    link-local address, so it shows before it has IPv4.
 *  - The sticky broadcast android.net.conn.TETHER_STATE_CHANGED (Tethering.java sends it with
 *    sendStickyBroadcastAsUser and no receiver permission), whose "tetherArray" extra lists the
 *    served interfaces.
 *  - [ConnectivityManager] Ethernet networks, for the case where the phone is a client of the Pi.
 *
 * Plus [UsbManager] for "an adapter is plugged in", which needs no USB permission: the device
 * list with class codes and IDs is readable by any app, and we never open the device.
 */
class LinkMonitor(context: Context) {
    private val app = context.applicationContext
    private val usb = app.getSystemService(Context.USB_SERVICE) as? UsbManager
    private val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _state = MutableStateFlow(LinkState())
    val state: StateFlow<LinkState> = _state

    @Volatile private var tethered: Set<String> = emptySet()
    private val clientNetworks = ConcurrentHashMap<Network, LinkProperties>()
    private var job: Job? = null
    private var scope: CoroutineScope? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_TETHER_STATE_CHANGED) {
                tethered = intent.getStringArrayListExtra(EXTRA_ACTIVE_TETHER).orEmpty().toSet()
            }
            pollSoon()
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            clientNetworks[network] = linkProperties
            pollSoon()
        }

        override fun onLost(network: Network) {
            clientNetworks.remove(network)
            pollSoon()
        }
    }

    /** Starts watching; polls every [POLL_MS] until [stop]. Safe to call again while running. */
    fun start(scope: CoroutineScope) {
        if (job != null) return
        this.scope = scope
        val filter = IntentFilter().apply {
            addAction(ACTION_TETHER_STATE_CHANGED)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        // Exported: the tether broadcast comes from the network stack's own UID on devices with
        // the mainline Tethering module, which a not-exported receiver would not hear.
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .apply { if (Build.VERSION.SDK_INT >= 31) addTransportType(NetworkCapabilities.TRANSPORT_USB) }
            // The Pi's network usually has no internet; don't ask for it.
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(request, networkCallback) }
        job = scope.launch {
            while (isActive) {
                poll()
                delay(POLL_MS)
            }
        }
    }

    fun stop() {
        job?.cancel() ?: return
        job = null
        runCatching { app.unregisterReceiver(receiver) }
        runCatching { cm.unregisterNetworkCallback(networkCallback) }
        clientNetworks.clear()
    }

    /** Re-reads everything now, for instance after the app was told about a USB attach. */
    fun pollSoon() {
        val scope = scope ?: return
        if (job?.isActive == true) scope.launch { poll() }
    }

    private suspend fun poll() {
        val next = withContext(Dispatchers.IO) { LinkState(usbAdapter = findUsbAdapter(), ifaces = readInterfaces()) }
        _state.value = next
    }

    private fun findUsbAdapter(): String? = try {
        usb?.deviceList?.values?.firstOrNull(::isNetworkAdapter)?.let { device ->
            device.productName?.takeIf { it.isNotBlank() }
                ?: "%04x:%04x".format(device.vendorId, device.productId)
        }
    } catch (e: RuntimeException) {
        null // Some devices without USB host support throw instead of returning an empty list.
    }

    private fun isNetworkAdapter(device: UsbDevice): Boolean {
        if (UsbNet.isKnownAdapter(device.vendorId, device.productId)) return true
        if (UsbNet.isNetworkFunction(device.deviceClass, device.deviceSubclass, device.deviceProtocol)) return true
        return (0 until device.interfaceCount).any { index ->
            val usbInterface = device.getInterface(index)
            UsbNet.isNetworkFunction(
                usbInterface.interfaceClass,
                usbInterface.interfaceSubclass,
                usbInterface.interfaceProtocol,
            )
        }
    }

    private fun readInterfaces(): List<LinkIface> {
        val all = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (e: Exception) {
            emptyList() // SocketException, and NullPointerException on a few OEM builds.
        }
        val clientNames = clientNetworks.values.mapNotNull { it.interfaceName }.toSet()
        val served = tethered
        return all.mapNotNull { nif ->
            val name = nif.name ?: return@mapNotNull null
            if (!UsbNet.isLinkInterfaceName(name)) return@mapNotNull null
            val v4 = try {
                nif.interfaceAddresses.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
            } catch (e: Exception) {
                null
            }
            val mode = when {
                v4 == null -> LinkMode.NO_ADDRESS
                name in served -> LinkMode.TETHERED
                name in clientNames -> LinkMode.CLIENT
                // An address on a wired interface that is not one of the phone's networks: the
                // phone is serving it, and the tether broadcast has not caught up (or was missed).
                else -> LinkMode.TETHERED
            }
            LinkIface(name, v4?.address as Inet4Address?, v4?.networkPrefixLength?.toInt() ?: 0, mode)
        }.sortedBy { it.name }
    }

    /**
     * The socket factory that reaches [address], or null for the default.
     *
     * A tethered (downstream) interface needs none: netd puts its subnet in the local_network
     * routing table, which every app's unbound sockets consult ahead of the default network
     * (RouteController.h: RULE_PRIORITY_LOCAL_NETWORK 20000 sits before IMPLICIT/DEFAULT_NETWORK).
     * An always-on or full-tunnel VPN sits earlier still (SECURE_VPN 13000) and can swallow that
     * traffic. A client Ethernet network that is not the phone's default has routes only in its
     * own table, so sockets must be bound to it with [Network.getSocketFactory].
     */
    fun socketFactoryFor(address: InetAddress): SocketFactory? {
        if (address !is Inet4Address) return null
        for ((network, properties) in clientNetworks) {
            val onLink = properties.linkAddresses.any { link ->
                val local = link.address
                local is Inet4Address && sameSubnet(local, address, link.prefixLength)
            }
            if (onLink) return network.socketFactory
        }
        return null
    }

    private fun sameSubnet(a: Inet4Address, b: Inet4Address, prefix: Int): Boolean {
        if (prefix !in 1..32) return false
        val mask = -1 shl (32 - prefix)
        return (toInt(a) and mask) == (toInt(b) and mask)
    }

    private fun toInt(address: Inet4Address): Int =
        address.address.fold(0) { acc, byte -> (acc shl 8) or (byte.toInt() and 0xFF) }

    companion object {
        const val POLL_MS = 1500L

        // TetheringManager.java (hidden constants; values unchanged from Android 8 to 16).
        const val ACTION_TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"
        const val EXTRA_ACTIVE_TETHER = "tetherArray"
    }
}
