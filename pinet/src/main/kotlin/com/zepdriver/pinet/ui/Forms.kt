package com.zepdriver.pinet.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import com.zepdriver.pinet.R
import com.zepdriver.pinet.core.AccessPointConfig
import com.zepdriver.pinet.core.DhcpServerConfig
import com.zepdriver.pinet.core.Ipv4Method
import com.zepdriver.pinet.core.PortalConfig
import com.zepdriver.pinet.core.WifiBand
import com.zepdriver.pinet.util.Cidr
import com.zepdriver.pinet.util.RangeProblem
import com.zepdriver.pinet.util.checkDhcpRange
import com.zepdriver.pinet.util.isDomainName
import com.zepdriver.pinet.util.isIpv4
import com.zepdriver.pinet.util.isLeaseTime
import com.zepdriver.pinet.util.isPort
import com.zepdriver.pinet.util.isPortalPath
import com.zepdriver.pinet.util.isSsid
import com.zepdriver.pinet.util.isWifiPassword
import com.zepdriver.pinet.util.parseCidr
import com.zepdriver.pinet.util.splitList

/*
 * The three forms that appear both on their own screens and in quick setup:
 * state that survives rotation, client-side validation, and the fields.
 */

@Composable
fun ipv4MethodLabel(method: Ipv4Method): String = stringResource(
    when (method) {
        Ipv4Method.AUTO -> R.string.method_auto
        Ipv4Method.MANUAL -> R.string.method_manual
        Ipv4Method.SHARED -> R.string.method_shared
        Ipv4Method.DISABLED -> R.string.method_disabled
        Ipv4Method.LINK_LOCAL -> R.string.method_link_local
    },
)

/** Error text for an optional CIDR field, or null. */
@Composable
fun cidrError(text: String, required: Boolean): String? {
    val value = text.trim()
    return when {
        value.isEmpty() -> if (required) stringResource(R.string.error_required) else null
        parseCidr(value)?.isHostAddress != true -> stringResource(R.string.error_cidr)
        else -> null
    }
}

// ---- Access point ----

class ApForm(
    val ssid: MutableState<String>,
    val password: MutableState<String>,
    val band: MutableState<WifiBand>,
    val channel: MutableState<String>,
    val hidden: MutableState<Boolean>,
    val address: MutableState<String>,
    val autoconnect: MutableState<Boolean>,
) {
    private val channelOk: Boolean
        get() {
            val text = channel.value.trim()
            if (text.isEmpty()) return true
            val number = text.toIntOrNull() ?: return false
            return if (band.value == WifiBand.BAND_2_4GHZ) number in 1..14 else number in 32..177
        }

    val channelValid: Boolean get() = channelOk
    val ssidValid: Boolean get() = isSsid(ssid.value)
    val passwordValid: Boolean get() = isWifiPassword(password.value, allowOpen = true)
    val addressValid: Boolean get() = address.value.isBlank() || parseCidr(address.value.trim())?.isHostAddress == true
    val valid: Boolean get() = ssidValid && passwordValid && channelValid && addressValid

    fun toConfig(device: String) = AccessPointConfig(
        device = device,
        ssid = ssid.value,
        password = password.value.ifEmpty { null },
        band = band.value,
        channel = channel.value.trim().toIntOrNull(),
        hidden = hidden.value,
        address = address.value.trim().ifEmpty { null },
        autoconnect = autoconnect.value,
    )
}

/** Form state seeded from [initial]; re-seeded when [key] (the device and what the Pi has stored) changes. */
@Composable
fun rememberApForm(key: Any?, initial: AccessPointConfig?, defaultSsid: String) = ApForm(
    ssid = rememberSaveable(key) { mutableStateOf(initial?.ssid ?: defaultSsid) },
    password = rememberSaveable(key) { mutableStateOf(initial?.password.orEmpty()) },
    band = rememberSaveable(key) { mutableStateOf(initial?.band ?: WifiBand.BAND_2_4GHZ) },
    channel = rememberSaveable(key) { mutableStateOf(initial?.channel?.toString().orEmpty()) },
    hidden = rememberSaveable(key) { mutableStateOf(initial?.hidden ?: false) },
    address = rememberSaveable(key) { mutableStateOf(initial?.address.orEmpty()) },
    autoconnect = rememberSaveable(key) { mutableStateOf(initial?.autoconnect ?: true) },
)

@Composable
fun ApFields(form: ApForm) {
    TextInput(
        value = form.ssid.value,
        onValueChange = { form.ssid.value = it },
        label = stringResource(R.string.field_ssid),
        error = if (form.ssidValid) null else stringResource(R.string.error_ssid),
        keyboard = KeyboardType.Text,
    )
    PasswordInput(
        value = form.password.value,
        onValueChange = { form.password.value = it },
        label = stringResource(R.string.field_wifi_password),
        error = if (form.passwordValid) null else stringResource(R.string.error_wifi_password),
        hint = stringResource(if (form.password.value.isEmpty()) R.string.ap_open_hint else R.string.ap_password_hint),
    )
    Text(stringResource(R.string.field_band))
    ChoiceChips(
        options = listOf(
            WifiBand.BAND_2_4GHZ to stringResource(R.string.band_24),
            WifiBand.BAND_5GHZ to stringResource(R.string.band_5),
        ),
        selected = form.band.value,
        onSelect = { form.band.value = it },
    )
    TextInput(
        value = form.channel.value,
        onValueChange = { form.channel.value = it.filter(Char::isDigit).take(3) },
        label = stringResource(R.string.field_channel),
        error = if (form.channelValid) null else stringResource(R.string.error_channel),
        hint = stringResource(R.string.channel_hint),
        keyboard = KeyboardType.Number,
    )
    TextInput(
        value = form.address.value,
        onValueChange = { form.address.value = it },
        label = stringResource(R.string.field_pi_address),
        error = cidrError(form.address.value, required = false),
        hint = stringResource(R.string.pi_address_hint),
        keyboard = KeyboardType.Uri,
    )
    SwitchRow(stringResource(R.string.field_hidden), form.hidden.value, { form.hidden.value = it })
    SwitchRow(stringResource(R.string.field_autoconnect), form.autoconnect.value, { form.autoconnect.value = it })
}

// ---- DHCP server ----

class DhcpForm(
    val start: MutableState<String>,
    val end: MutableState<String>,
    val lease: MutableState<String>,
    val dns: MutableState<String>,
    val domain: MutableState<String>,
) {
    fun rangeProblem(subnet: Cidr?): RangeProblem? = checkDhcpRange(start.value.trim(), end.value.trim(), subnet)
    val leaseValid: Boolean get() = lease.value.isBlank() || isLeaseTime(lease.value.trim())
    val dnsValid: Boolean get() = splitList(dns.value).all(::isIpv4)
    val domainValid: Boolean get() = domain.value.isBlank() || isDomainName(domain.value.trim())

    fun valid(subnet: Cidr?): Boolean = rangeProblem(subnet) == null && leaseValid && dnsValid && domainValid

    fun toConfig() = DhcpServerConfig(
        rangeStart = start.value.trim().ifEmpty { null },
        rangeEnd = end.value.trim().ifEmpty { null },
        leaseTime = lease.value.trim().ifEmpty { null },
        dnsServers = splitList(dns.value),
        domain = domain.value.trim().ifEmpty { null },
    )
}

@Composable
fun rememberDhcpForm(key: Any?, initial: DhcpServerConfig?) = DhcpForm(
    start = rememberSaveable(key) { mutableStateOf(initial?.rangeStart.orEmpty()) },
    end = rememberSaveable(key) { mutableStateOf(initial?.rangeEnd.orEmpty()) },
    lease = rememberSaveable(key) { mutableStateOf(initial?.leaseTime.orEmpty()) },
    dns = rememberSaveable(key) { mutableStateOf(initial?.dnsServers.orEmpty().joinToString(", ")) },
    domain = rememberSaveable(key) { mutableStateOf(initial?.domain.orEmpty()) },
)

/**
 * [subnet] is the Pi's address on the served network when known, to check the range against.
 * [withRange] is false for the defaults shared by all networks: an address range only fits one.
 */
@Composable
fun DhcpFields(form: DhcpForm, subnet: Cidr?, withRange: Boolean = true) {
    val rangeError = when (form.rangeProblem(subnet)) {
        null -> null
        RangeProblem.NEED_BOTH -> stringResource(R.string.error_range_both)
        RangeProblem.BAD_ADDRESS -> stringResource(R.string.error_ipv4)
        RangeProblem.START_AFTER_END -> stringResource(R.string.error_range_order)
        RangeProblem.OUTSIDE_SUBNET -> stringResource(R.string.error_range_subnet)
    }
    if (withRange) {
        TextInput(
            value = form.start.value,
            onValueChange = { form.start.value = it },
            label = stringResource(R.string.field_range_start),
            error = rangeError,
            keyboard = KeyboardType.Uri,
        )
        TextInput(
            value = form.end.value,
            onValueChange = { form.end.value = it },
            label = stringResource(R.string.field_range_end),
            error = rangeError,
            hint = stringResource(R.string.range_hint),
            keyboard = KeyboardType.Uri,
        )
    }
    TextInput(
        value = form.lease.value,
        onValueChange = { form.lease.value = it },
        label = stringResource(R.string.field_lease),
        error = if (form.leaseValid) null else stringResource(R.string.error_lease),
        hint = stringResource(R.string.lease_hint),
    )
    TextInput(
        value = form.dns.value,
        onValueChange = { form.dns.value = it },
        label = stringResource(R.string.field_dns_servers),
        error = if (form.dnsValid) null else stringResource(R.string.error_dns),
        hint = stringResource(R.string.dns_servers_hint),
        keyboard = KeyboardType.Uri,
    )
    TextInput(
        value = form.domain.value,
        onValueChange = { form.domain.value = it },
        label = stringResource(R.string.field_domain),
        error = if (form.domainValid) null else stringResource(R.string.error_domain),
    )
}

// ---- Captive portal ----

class PortalForm(
    val port: MutableState<String>,
    val path: MutableState<String>,
    val catchAll: MutableState<Boolean>,
) {
    val portValid: Boolean get() = isPort(port.value)
    val pathValid: Boolean get() = isPortalPath(path.value)
    val valid: Boolean get() = portValid && pathValid

    fun toConfig(device: String) = PortalConfig(device, port.value.toInt(), path.value, catchAll.value)
}

@Composable
fun rememberPortalForm(key: Any?, initial: PortalConfig?) = PortalForm(
    port = rememberSaveable(key) { mutableStateOf((initial?.port ?: 8080).toString()) },
    path = rememberSaveable(key) { mutableStateOf(initial?.path ?: "/") },
    catchAll = rememberSaveable(key) { mutableStateOf(initial?.catchAllDns ?: true) },
)

@Composable
fun PortalFields(form: PortalForm) {
    TextInput(
        value = form.port.value,
        onValueChange = { form.port.value = it.filter(Char::isDigit).take(5) },
        label = stringResource(R.string.field_portal_port),
        error = if (form.portValid) null else stringResource(R.string.error_port),
        hint = stringResource(R.string.portal_port_hint),
        keyboard = KeyboardType.Number,
    )
    TextInput(
        value = form.path.value,
        onValueChange = { form.path.value = it },
        label = stringResource(R.string.field_portal_path),
        error = if (form.pathValid) null else stringResource(R.string.error_path),
        keyboard = KeyboardType.Uri,
    )
    SwitchRow(
        label = stringResource(R.string.field_catch_all),
        checked = form.catchAll.value,
        onCheckedChange = { form.catchAll.value = it },
        hint = stringResource(R.string.catch_all_hint),
    )
}
