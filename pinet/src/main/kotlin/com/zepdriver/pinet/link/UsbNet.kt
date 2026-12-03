package com.zepdriver.pinet.link

/**
 * Tells USB network adapters from other USB devices by their descriptors.
 * Mirrors res/xml/usb_device_filter.xml (which launches the app on attach);
 * this copy is for noticing an adapter while the app is already open.
 */
object UsbNet {
    private const val CLASS_COMM = 2
    private const val CLASS_WIRELESS = 0xE0
    private const val CLASS_MISC = 0xEF

    /** True for an interface (or device) descriptor of a CDC ECM/EEM/NCM or RNDIS function. */
    fun isNetworkFunction(usbClass: Int, subclass: Int, protocol: Int): Boolean = when (usbClass) {
        CLASS_COMM -> subclass == 6 || subclass == 12 || subclass == 13 || (subclass == 2 && protocol == 0xFF)
        CLASS_WIRELESS -> subclass == 1 && protocol == 3
        CLASS_MISC -> subclass == 4 && protocol == 1
        else -> false
    }

    /** Adapters and gadgets whose interfaces are vendor-specific, so only their IDs give them away. */
    fun isKnownAdapter(vendorId: Int, productId: Int): Boolean = when (vendorId) {
        0x0B95 -> true // ASIX
        0x0BDA -> productId in setOf(0x8152, 0x8153, 0x8155, 0x8156) // Realtek
        0x0424 -> productId in setOf(0x7500, 0x7800, 0x7850, 0x9500, 0xEC00) // Microchip/SMSC
        0x0525 -> productId == 0xA4A1 || productId == 0xA4A2 // Linux Ethernet gadget
        0x1D6B -> productId == 0x0104 // Linux composite gadget
        else -> false
    }

    /**
     * Interface names Android gives a USB or wired link: eth0 for adapters and for gadgets
     * with a universally administered MAC, usb0 for gadgets with a random one, rndis0/ncm0
     * when the phone itself is the USB-tethering gadget (a Pi acting as USB host).
     */
    fun isLinkInterfaceName(name: String): Boolean = Regex("(eth|usb|rndis|ncm)\\d+").matches(name)
}
