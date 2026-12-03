package com.zepdriver.pinet.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.zepdriver.pinet.R
import com.zepdriver.pinet.core.ConnectionProfile
import com.zepdriver.pinet.core.Ipv4Config
import com.zepdriver.pinet.core.Ipv4Method
import com.zepdriver.pinet.util.isIpv4
import com.zepdriver.pinet.util.parseCidr
import com.zepdriver.pinet.util.parseIpv4
import com.zepdriver.pinet.util.splitList
import com.zepdriver.pinet.vm.PiData
import com.zepdriver.pinet.vm.PiNetViewModel
import com.zepdriver.pinet.vm.SessionUi

/** Addressing: how each connection gets its IPv4 address, the Pi's DHCP server, and who holds a lease. */
@Composable
fun AddressesScreen(ui: SessionUi, data: PiData, vm: PiNetViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val titles = listOf(R.string.addr_tab_connections, R.string.addr_tab_dhcp, R.string.addr_tab_leases)
    Column(Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = tab) {
            titles.forEachIndexed { index, title ->
                Tab(selected = tab == index, onClick = { tab = index }, text = { Text(stringResource(title)) })
            }
        }
        when (tab) {
            0 -> ConnectionsTab(ui, data, vm)
            1 -> DhcpServerTab(ui, data, vm)
            else -> ScreenColumn {
                SectionCard(stringResource(R.string.leases_title)) { LeaseList(data.leases, showDevice = true) }
            }
        }
    }
}

@Composable
private fun ConnectionsTab(ui: SessionUi, data: PiData, vm: PiNetViewModel) {
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    var editing by rememberSaveable { mutableStateOf(listOf<String>()) }
    val guard = remember { Guard() }
    val profiles = data.connections.filter { it.type != "loopback" }
    val chosen = profiles.filter { it.uuid in selected }

    ScreenColumn {
        Hint(stringResource(R.string.addr_connections_hint))
        Button(
            enabled = chosen.isNotEmpty() && ui.busy == null,
            onClick = { editing = chosen.map { it.uuid } },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.addr_change_selected, chosen.size)) }

        for (profile in profiles) {
            val checked = profile.uuid in selected
            SectionCard(title = null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(checked, role = Role.Checkbox) {
                            selected = if (it) selected + profile.uuid else selected - profile.uuid
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(checked = checked, onCheckedChange = null)
                    Column(Modifier.weight(1f)) {
                        Text(profile.name, style = MaterialTheme.typography.titleSmall)
                        Hint(
                            listOfNotNull(
                                profile.device,
                                stringResource(if (profile.active) R.string.active else R.string.inactive),
                            ).joinToString(" · "),
                        )
                    }
                    if (data.isManagement(profile)) Badge(stringResource(R.string.mgmt_badge))
                }
                Text(
                    listOfNotNull(
                        ipv4MethodLabel(profile.ipv4.method),
                        profile.ipv4.address,
                        profile.ipv4.gateway?.let { stringResource(R.string.addr_via, it) },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (profile.ipv4.dns.isNotEmpty()) Hint(stringResource(R.string.addr_dns, profile.ipv4.dns.joinToString()))
                TextButton(enabled = ui.busy == null, onClick = { editing = listOf(profile.uuid) }) {
                    Text(stringResource(R.string.edit))
                }
            }
        }
    }

    val targets = profiles.filter { it.uuid in editing }
    if (targets.isNotEmpty()) Ipv4Dialog(targets, data, vm, guard) { editing = emptyList() }
    GuardDialog(guard)
}

/** Sets the IPv4 method of one connection, or the same on several. Asks first when one of them carries this session. */
@Composable
fun Ipv4Dialog(
    profiles: List<ConnectionProfile>,
    data: PiData,
    vm: PiNetViewModel,
    guard: Guard,
    onDismiss: () -> Unit,
) {
    // Start from what they have when they agree, otherwise from a blank DHCP-client form.
    val initial = profiles.map { it.ipv4 }.distinct().singleOrNull() ?: Ipv4Config(Ipv4Method.AUTO)
    val key = profiles.map { it.uuid }
    var method by rememberSaveable(key) {
        mutableStateOf(if (initial.method == Ipv4Method.LINK_LOCAL) Ipv4Method.AUTO else initial.method)
    }
    var address by rememberSaveable(key) { mutableStateOf(initial.address.orEmpty()) }
    var gateway by rememberSaveable(key) { mutableStateOf(initial.gateway.orEmpty()) }
    var dns by rememberSaveable(key) { mutableStateOf(initial.dns.joinToString(", ")) }

    val usesAddress = method == Ipv4Method.MANUAL || method == Ipv4Method.SHARED
    val usesGateway = method == Ipv4Method.MANUAL
    val usesDns = method == Ipv4Method.MANUAL || method == Ipv4Method.AUTO
    val addressError = if (usesAddress) cidrError(address, required = method == Ipv4Method.MANUAL) else null
    val cidr = parseCidr(address.trim())
    val gatewayText = gateway.trim()
    val gatewayError = when {
        !usesGateway || gatewayText.isEmpty() -> null
        !isIpv4(gatewayText) -> stringResource(R.string.error_ipv4)
        cidr != null && !cidr.contains(parseIpv4(gatewayText) ?: 0) -> stringResource(R.string.error_gateway_subnet)
        else -> null
    }
    val dnsError = if (usesDns && !splitList(dns).all(::isIpv4)) stringResource(R.string.error_dns) else null
    val risky = profiles.any(data::isManagement)
    val label = if (profiles.size == 1) {
        stringResource(R.string.action_ipv4_one, profiles.first().name)
    } else {
        pluralStringResource(R.plurals.action_ipv4_many, profiles.size, profiles.size)
    }

    FormDialog(
        title = if (profiles.size == 1) profiles.first().name else stringResource(R.string.addr_change_selected, profiles.size),
        confirmLabel = stringResource(R.string.apply),
        confirmEnabled = addressError == null && gatewayError == null && dnsError == null,
        onConfirm = {
            val config = Ipv4Config(
                method = method,
                address = address.trim().takeIf { usesAddress && it.isNotEmpty() },
                gateway = gatewayText.takeIf { usesGateway && it.isNotEmpty() },
                dns = if (usesDns) splitList(dns) else emptyList(),
            )
            val uuids = profiles.map { it.uuid }
            onDismiss()
            guard.run(risky) { vm.act(label) { it.setIpv4(uuids, config) } }
        },
        onDismiss = onDismiss,
    ) {
        if (risky) WarningCard(stringResource(R.string.mgmt_edit_warning), strong = true)
        if (profiles.size > 1) Hint(profiles.joinToString { it.name })
        ChoiceChips(
            options = listOf(Ipv4Method.AUTO, Ipv4Method.MANUAL, Ipv4Method.SHARED, Ipv4Method.DISABLED).map { it to ipv4MethodLabel(it) },
            selected = method,
            onSelect = { method = it },
        )
        Hint(
            stringResource(
                when (method) {
                    Ipv4Method.AUTO -> R.string.method_auto_hint
                    Ipv4Method.MANUAL -> R.string.method_manual_hint
                    Ipv4Method.SHARED -> R.string.method_shared_hint
                    else -> R.string.method_disabled_hint
                },
            ),
        )
        if (usesAddress) {
            TextInput(
                value = address,
                onValueChange = { address = it },
                label = stringResource(R.string.field_address_cidr),
                error = addressError,
                hint = when {
                    method == Ipv4Method.SHARED -> stringResource(R.string.pi_address_hint)
                    profiles.size > 1 -> stringResource(R.string.addr_same_address_hint)
                    else -> null
                },
                keyboard = KeyboardType.Uri,
            )
        }
        if (usesGateway) {
            TextInput(gateway, { gateway = it }, stringResource(R.string.field_gateway), error = gatewayError, keyboard = KeyboardType.Uri)
        }
        if (usesDns) {
            TextInput(
                value = dns,
                onValueChange = { dns = it },
                label = stringResource(R.string.field_dns),
                error = dnsError,
                hint = stringResource(R.string.dns_list_hint),
                keyboard = KeyboardType.Uri,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DhcpServerTab(ui: SessionUi, data: PiData, vm: PiNetViewModel) {
    // "" is the defaults for all shared networks; otherwise a device name.
    var scope by rememberSaveable { mutableStateOf(PiData.DHCP_DEFAULTS) }
    val served = data.servedDevices
    val scopes = (listOf(PiData.DHCP_DEFAULTS) + served.map { it.name } + data.dhcp.keys).distinct()
    if (scope !in scopes) scope = PiData.DHCP_DEFAULTS
    val existing = data.dhcp[scope]
    val device = data.device(scope.ifEmpty { null })
    val subnet = device?.ipv4?.firstOrNull()?.let(::parseCidr)
    val form = rememberDhcpForm(scope to existing, existing)
    val guard = remember { Guard() }
    val risky = if (scope.isEmpty()) served.any { it.isManagementLink } else device?.isManagementLink == true
    val target = scope.ifEmpty { null }
    val scopeName = if (scope.isEmpty()) stringResource(R.string.dhcp_scope_all) else scope
    val saveLabel = stringResource(R.string.action_dhcp_save, scopeName)
    val removeLabel = stringResource(R.string.action_dhcp_remove, scopeName)

    ScreenColumn {
        SectionCard(stringResource(R.string.dhcp_scope)) {
            ChoiceChips(
                options = scopes.map { it to if (it.isEmpty()) stringResource(R.string.dhcp_scope_all) else it },
                selected = scope,
                onSelect = { scope = it },
            )
            Hint(stringResource(if (scope.isEmpty()) R.string.dhcp_scope_all_hint else R.string.dhcp_scope_device_hint))
            if (served.isEmpty()) Hint(stringResource(R.string.dhcp_no_served))
            device?.ipv4?.firstOrNull()?.let { Hint(stringResource(R.string.ap_pi_address, it)) }
        }
        SectionCard(stringResource(R.string.dhcp_settings)) {
            Hint(stringResource(if (existing == null) R.string.dhcp_unset else R.string.dhcp_set))
            DhcpFields(form, subnet, withRange = target != null)
            HorizontalDivider()
            Hint(stringResource(R.string.dhcp_restart_hint))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = ui.busy == null && (form.valid(subnet) || target == null && form.valid(null)),
                    onClick = {
                        // The defaults carry no range (the Pi refuses one there).
                        val config = form.toConfig().let { if (target == null) it.copy(rangeStart = null, rangeEnd = null) else it }
                        guard.run(risky) { vm.act(saveLabel) { it.setDhcpServer(target, config) } }
                    },
                ) { Text(stringResource(R.string.save)) }
                if (existing != null) {
                    OutlinedButton(
                        enabled = ui.busy == null,
                        onClick = { guard.run(risky) { vm.act(removeLabel) { it.setDhcpServer(target, null) } } },
                    ) { Text(stringResource(R.string.dhcp_remove)) }
                }
            }
        }
    }
    GuardDialog(guard)
}
