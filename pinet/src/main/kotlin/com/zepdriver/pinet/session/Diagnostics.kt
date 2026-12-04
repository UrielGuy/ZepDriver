package com.zepdriver.pinet.session

import com.zepdriver.pinet.core.WifiNetwork
import com.zepdriver.pinet.vm.PiData

/**
 * A read-only report for working out why the app and the Pi disagree: what the
 * Pi prints for the commands PiNet reads, next to what the app made of it.
 * Nothing is changed on the Pi, and no Wi-Fi password is asked for.
 */
object Diagnostics {
    private const val PROFILE_FIELDS = "connection.id,connection.uuid,connection.type,connection.interface-name," +
        "connection.autoconnect,ipv4.method,802-11-wireless.ssid,802-11-wireless.mode,GENERAL.DEVICES,GENERAL.STATE"
    private const val SCAN_FIELDS = "IN-USE,BSSID,SSID,CHAN,FREQ,SIGNAL,SECURITY"

    /** Run with sudo: a rescan and some profile fields need root. */
    val COMMAND = """
        |export LC_ALL=C.UTF-8 PATH="${'$'}PATH:/usr/sbin:/sbin"
        |echo "== general =="; nmcli -t -f RUNNING,VERSION,STATE general 2>&1
        |echo "== devices =="; nmcli -t -f DEVICE,TYPE,STATE,CON-UUID device 2>&1
        |echo "== radio =="; nmcli radio 2>&1
        |for r in /sys/class/rfkill/rfkill*; do [ -e "${'$'}r/type" ] && echo "rfkill ${'$'}(cat "${'$'}r/type") soft=${'$'}(cat "${'$'}r/soft") hard=${'$'}(cat "${'$'}r/hard")"; done
        |echo "country=${'$'}(iw reg get 2>/dev/null | sed -n 's/^country \([^:]*\):.*/\1/p' | head -n 1)"
        |echo "== iw dev =="; iw dev 2>&1
        |echo "== device show =="
        |nmcli -t -f GENERAL.DEVICE,GENERAL.TYPE,GENERAL.STATE,GENERAL.CONNECTION,GENERAL.CON-UUID,IP4.ADDRESS,IP4.GATEWAY device show 2>&1
        |echo "== wifi list (cached) =="; nmcli -t -f $SCAN_FIELDS device wifi list --rescan no 2>&1; echo "exit=${'$'}?"
        |echo "== wifi list (rescan) =="; nmcli --wait 20 -t -f $SCAN_FIELDS device wifi list --rescan yes 2>&1; echo "exit=${'$'}?"
        |echo "== profiles (no secrets) =="
        |for u in ${'$'}(nmcli -g UUID connection show 2>/dev/null); do nmcli -t -f $PROFILE_FIELDS connection show "${'$'}u" 2>&1; echo "=="; done
        |echo "== other access-point software =="
        |for s in hostapd dnsmasq dhcpcd wpa_supplicant; do echo "${'$'}s: ${'$'}(systemctl is-active ${'$'}s 2>&1)"; done
        |echo "== NetworkManager log (Wi-Fi lines) =="
        |journalctl -u NetworkManager --no-pager -n 300 2>&1 | grep -iE 'wlan|wifi|802-11|scan|supplicant| ap |access point' | tail -n 30
        |true
        |""".trimMargin()

    /** What the app understood from its last refresh. */
    fun parsedSummary(data: PiData?, wifi: Map<String, List<WifiNetwork>>): String = buildString {
        appendLine("== what PiNet parsed ==")
        if (data == null) {
            appendLine("(nothing loaded)")
            return@buildString
        }
        appendLine("NetworkManager: ${data.info.networkManagerVersion}; sudo: ${data.info.sudoWorks}; management link: ${data.info.managementDevice}")
        data.info.problems.forEach { appendLine("problem: $it") }
        data.loadErrors.forEach { appendLine("load error: $it") }
        for (d in data.devices) appendLine("device ${d.name}: type=${d.type} state=${d.state} connection=${d.connection}")
        for (p in data.connections) {
            appendLine("profile ${p.name}: type=${p.type} ap=${p.isAccessPoint} device=${p.device} active=${p.active} ipv4=${p.ipv4.method}")
        }
        appendLine("Wi-Fi devices: ${data.wifiDevices.joinToString { it.name }.ifEmpty { "(none)" }}")
        appendLine("access points found: ${data.accessPoints.keys.joinToString().ifEmpty { "(none)" }}")
        for ((device, list) in wifi) appendLine("scan on $device: ${list.size} networks")
    }
}
