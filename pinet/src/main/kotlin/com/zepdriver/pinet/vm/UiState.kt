package com.zepdriver.pinet.vm

import com.zepdriver.pinet.core.AccessPointConfig
import com.zepdriver.pinet.core.ConnectionProfile
import com.zepdriver.pinet.core.Device
import com.zepdriver.pinet.core.DeviceType
import com.zepdriver.pinet.core.DhcpLease
import com.zepdriver.pinet.core.DhcpServerConfig
import com.zepdriver.pinet.core.HostKey
import com.zepdriver.pinet.core.Ipv4Method
import com.zepdriver.pinet.core.PortalConfig
import com.zepdriver.pinet.core.SystemInfo
import com.zepdriver.pinet.core.WifiNetwork
import com.zepdriver.pinet.link.LinkState
import com.zepdriver.pinet.tether.TetherAbility

/** A machine on the link that answered on the SSH port. */
data class Candidate(val address: String, val banner: String?) {
    /** Raspberry Pi OS is Debian, and its sshd says so in its banner. */
    val looksLikePi: Boolean
        get() = banner?.let { it.contains("Debian", ignoreCase = true) || it.contains("Raspbian", ignoreCase = true) } == true
}

data class ConnectUi(
    val link: LinkState = LinkState(),
    val tetherAbility: TetherAbility,
    val tetherPhase: TetherPhase = TetherPhase.IDLE,
    /** Why the automatic start did not work, for the curious; null when it was never tried. */
    val tetherFailure: String? = null,
    val graceElapsed: Boolean = false,
    val scanning: Boolean = false,
    val candidates: List<Candidate> = emptyList(),
    val host: String = "",
    val port: String = "22",
    val user: String = "",
    val password: String = "",
    val remember: Boolean = false,
    /** Add the typed credentials to the library on a successful sign-in. */
    val addToLibrary: Boolean = false,
    val signingIn: Boolean = false,
    /** Non-null while the saved credentials are being tried automatically. */
    val autoTry: AutoTry? = null,
    val error: String? = null,
) {
    val steps: ConnectSteps
        get() = connectSteps(
            ConnectProgress(
                linkPresent = link.present,
                usable = link.usable.isNotEmpty(),
                tetherPhase = tetherPhase,
                graceElapsed = graceElapsed,
                candidates = candidates.size,
                scanning = scanning,
                hostEntered = host.isNotBlank(),
                signingIn = signingIn || autoTry != null,
            ),
        )
}

/** Progress of the automatic sweep through the saved credentials. */
data class AutoTry(val label: String, val index: Int, val total: Int)

/** What the credential-library screen shows. */
data class LibraryUi(
    val entries: List<com.zepdriver.pinet.data.CredentialView> = emptyList(),
    val autoTryEnabled: Boolean = true,
)

/** The server's key differs from the one remembered for this address. */
data class HostKeyPrompt(val key: HostKey, val knownFingerprint: String)

/** Everything read from the Pi in one refresh. */
data class PiData(
    val info: SystemInfo,
    val devices: List<Device>,
    val connections: List<ConnectionProfile>,
    val leases: List<DhcpLease>,
    val portals: List<PortalConfig>,
    /** Access point profiles by Wi-Fi device name. */
    val accessPoints: Map<String, AccessPointConfig>,
    /** DHCP server settings by device name; [DHCP_DEFAULTS] for the defaults of all shared networks. */
    val dhcp: Map<String, DhcpServerConfig>,
    /** Parts of the refresh the Pi refused, as messages. */
    val loadErrors: List<String>,
) {
    val wifiDevices: List<Device> get() = devices.filter { it.type == DeviceType.WIFI }

    fun device(name: String?): Device? = devices.firstOrNull { it.name == name }

    fun profileOf(device: Device): ConnectionProfile? = connections.firstOrNull { it.uuid == device.connectionUuid }

    /** Devices on which the Pi is gateway and DHCP server right now. */
    val servedDevices: List<Device>
        get() = devices.filter { profileOf(it)?.ipv4?.method == Ipv4Method.SHARED }

    /** True when changing [profile] can cut this SSH session. */
    fun isManagement(profile: ConnectionProfile): Boolean =
        devices.any { it.isManagementLink && (it.connectionUuid == profile.uuid || it.name == profile.device) }

    companion object {
        const val DHCP_DEFAULTS = ""
    }
}

data class Notice(val text: String, val isError: Boolean)

data class QuickStep(val label: String, val status: StepStatus, val detail: String? = null)

data class SessionUi(
    /** user@host, for the top bar. */
    val title: String,
    val demo: Boolean,
    val hostKeyFingerprint: String?,
    val data: PiData? = null,
    val loading: Boolean = false,
    /** Scan results by Wi-Fi device name. */
    val wifi: Map<String, List<WifiNetwork>> = emptyMap(),
    val wifiScanning: Boolean = false,
    /** The change being made right now, as shown to the user; null when idle. */
    val busy: String? = null,
    val lost: Boolean = false,
    val reconnecting: Boolean = false,
    val notice: Notice? = null,
    val quick: List<QuickStep> = emptyList(),
    val quickRunning: Boolean = false,
    /** The last diagnostics report, shown until dismissed. */
    val diagnostics: String? = null,
    val diagnosticsRunning: Boolean = false,
)
